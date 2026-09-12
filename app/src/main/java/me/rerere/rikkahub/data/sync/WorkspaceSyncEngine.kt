package me.rerere.rikkahub.data.sync

import android.content.ContentResolver
import android.content.Context
import android.util.Log
import android.webkit.MimeTypeMap
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import me.rerere.common.android.Logging
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.data.workspace.GitignoreRules
import me.rerere.rikkahub.utils.fileSizeToString
import me.rerere.workspace.WorkspaceStorageArea
import java.io.File
import java.io.InputStream
import java.util.zip.CRC32

/** 内部扫描结果：文件状态 + 目录指纹 + 逻辑空目录 + 物理真空目录 */
data class InternalScanResult(
    val files: Map<String, SyncFileState>,
    val directories: Map<String, DirFingerprint>,
    val emptyDirs: Set<String> = emptySet(),
    val physicallyEmptyDirs: Set<String> = emptySet(),
)

/** 外部扫描结果：文件状态（hash 懒加载，未计算为 ""）+ 目录指纹 + 逻辑空目录 + 物理真空目录 */
data class ExternalScanResult(
    val files: Map<String, SyncFileState>,
    val directories: Map<String, DirFingerprint>,
    val emptyDirs: Set<String> = emptySet(),
    val physicallyEmptyDirs: Set<String> = emptySet(),
)

/**
 * DocumentFile 缓存：扫描外部目录时按路径（相对根目录）填充，
 * 对比（hash 解析）与执行（定位/写入）阶段直接取用，避免 SAF 逐层 findFile。
 * - [dirs]：目录路径 → 目录 DocumentFile（含根目录 ""）
 * - [files]：文件路径 → 文件 DocumentFile（仅在遍历到真实子项时填充）
 */
class DocumentCache {
    val dirs = linkedMapOf<String, DocumentFile>()
    val files = linkedMapOf<String, DocumentFile>()
}

/** 同步链路阶段标识，用于把异常翻译成用户可读文案 */
enum class SyncStage { SCAN_INTERNAL, SCAN_EXTERNAL, COMPARE, EXECUTE }

/** 携带阶段的同步异常；[stage] 供上层决定展示文案 */
class SyncStageException(val stage: SyncStage, cause: Throwable?) :
    Exception(cause?.message ?: stage.name, cause)

/** 「写回/导入执行」底层失败原因；携带相对路径，由 UI 层翻译为本地化文案 */
enum class WorkspaceSyncFailureReason {
    CREATE_DIR_FAILED,
    CREATE_FILE_FAILED,
    OPEN_STREAM_FAILED,
    SOURCE_MISSING,
    READ_SOURCE_FAILED,
}

/** 执行阶段底层 I/O / SAF 失败（含相对路径）；message 保留路径便于日志排查 */
class WorkspaceSyncException(
    val reason: WorkspaceSyncFailureReason,
    val path: String,
    cause: Throwable? = null,
) : Exception(path, cause)

/**
 * 工作区「导回原处」核心逻辑：扫描 → 直接对比 → 预览 → 执行写入 → 快照更新。
 *
 * 路径约定（内部与外部完全一致，均不含 syncRoot 前缀）：
 * - 内部：files/<syncRoot>/<rel> 中的 <rel>（相对导入根目录）
 * - 外部：<treeRoot>/<rel> 中的 <rel>（相对 SAF tree 根目录）
 *
 * 对比规则（严格 rsync 语义，快照 B 不再参与操作类型判断）：
 * - CREATE：A 有，C 无 → 写入外部
 * - DELETE：A 无，C 有 → 从外部删除
 * - MODIFY：A 有，C 有，size 不同 → 覆盖外部；size 相同但内容 hash 不同（完整模式）→ 覆盖外部
 * - 相同：A 有，C 有，size 相同（快速模式），或 size 与 hash 均相同（完整模式）→ 无操作
 * - IGNORE：匹配排除规则 → 扫描阶段即剪枝，后续逻辑完全不可见
 *
 * 容错（单文件熔断）：扫描 / 对比 / 删除阶段单个文件打不开、读不了、SAF 抛异常时，
 * 只跳过该文件并记录警告日志，绝不让整个协程崩溃；写入阶段失败保持致命（数据完整性）。
 *
 * 快照 B 仅用于两处：
 * 1. 外部扫描的目录指纹短路（指纹一致 → 子树整体复用快照文件记录，但 hash 强制置空，
 *    由比对阶段重新验算内容，保证同尺寸变更不漏检）
 * 2. 同步完成后记录新的 A 状态（供下次指纹短路）
 */
object WorkspaceSyncEngine {

    private const val TAG = "WorkspaceSyncEngine"

    /** 进度回调中「总数未知」的哨兵值（扫描阶段无法预知总文件数，UI 显示不确定进度） */
    const val UNKNOWN_TOTAL = -1

    /**
     * 完整模式并发校验内容时，同时开启的协程数（批量分块，每块回调一次进度）。
     * 保持 8~12：Android 进程 fd 上限通常 1024，应用自身（数据库 / 网络 / SAF 等）已占用不少，
     * 并发开流过多会触发 "Too many open files" 崩溃；12 路并发对 2000 文件约 167 批，足够快。
     */
    private const val HASH_CONCURRENCY = 16

    /**
     * 扫描内部文件区（本地文件）。
     * 排除 `.rikkahub` / `.l2s.` 等元数据与命中排除规则的内容；
     * 同时收集空目录（整棵子树无可见文件，根目录除外）以同步目录结构。
     *
     * 单文件熔断：单个文件打不开 / 读不了 / 算 hash 失败 → 跳过该文件并记录警告，
     * 不影响其余文件与整个协程。
     *
     * @param withHash 是否 eager 计算内容 hash；快速模式传 false（仅收集尺寸，省去本地读文件）
     * @param onProgress 每处理一个可见文件回调一次 (done, total)；total 为 [UNKNOWN_TOTAL]
     */
    suspend fun scanInternal(
        filesDir: File,
        syncRoot: String,
        rules: GitignoreRules,
        withHash: Boolean = true,
        onProgress: suspend (done: Int, total: Int) -> Unit = { _, _ -> },
        scope: String = "",
    ): InternalScanResult = withContext(Dispatchers.IO) {
        val root = File(filesDir, syncRoot)
        if (!root.isDirectory) return@withContext InternalScanResult(emptyMap(), emptyMap())
        val files = linkedMapOf<String, SyncFileState>()
        val directories = linkedMapOf<String, DirFingerprint>()
        val emptyDirs = linkedSetOf<String>()
        val physicallyEmptyDirs = linkedSetOf<String>()

        /** 返回该目录子树内的可见文件总数（用于判定空目录） */
        suspend fun walk(dir: File, parentKey: String): Int {
            val entries = mutableListOf<String>()
            var directFileCount = 0
            var subtreeFileCount = 0
            val children = runCatching { dir.listFiles() }.getOrElse { e ->
                Log.w(TAG, "scanInternal: 无法列出目录「${parentKey.ifBlank { "/" } }」，已跳过: $e")
                emptyArray()
            } ?: emptyArray()
            for (f in children) {
                currentCoroutineContext().ensureActive()
                val name = runCatching { f.name }.getOrNull() ?: continue
                if (name.startsWith(".l2s.") || name == ".rikkahub") continue
                val isDir = runCatching { f.isDirectory }.getOrDefault(false)
                if (rules.shouldIgnore(name, parentKey, isDir)) continue
                val key = if (parentKey.isEmpty()) name else "$parentKey/$name"
                if (isDir) {
                    subtreeFileCount += walk(f, key)
                    directories[key]?.let { entries += "$name:d:${it.childHash}" }
                } else {
                    val state = runCatching { fileState(f, withHash) }.getOrElse { e ->
                        Log.w(TAG, "scanInternal: 文件「$key」无法读取，已跳过: $e")
                        null
                    }
                    if (state != null) {
                        files[key] = state
                        entries += fileEntryDescriptor(name, state.size, state.mtime)
                        directFileCount++
                        onProgress(files.size, UNKNOWN_TOTAL)
                    }
                }
            }
            subtreeFileCount += directFileCount
            directories[parentKey] = dirFingerprint(entries, directFileCount)
            // 空目录 = 子树无可见文件（逻辑空），作为结构镜像对象记录：
            // 源侧存在 → 目标侧应创建（含仅含被忽略内容的目录）
            if (subtreeFileCount == 0 && parentKey.isNotEmpty()) {
                emptyDirs += parentKey
            }
            // 物理真空目录单独记录：删除阶段只删得了真空目录，
            // DELETE_DIR 判定必须用它，否则目录含被忽略内容删不掉 → 幽灵预览
            if (parentKey.isNotEmpty() && children.isEmpty()) {
                physicallyEmptyDirs += parentKey
            }
            return subtreeFileCount
        }

        when {
            scope.isEmpty() -> walk(root, "")
            else -> {
                val scopeFile = File(root, scope)
                when {
                    scopeFile.isDirectory -> walk(scopeFile, scope)
                    scopeFile.isFile -> {
                        // 单文件范围：只收录目标文件本身（被排除规则忽略的文件不进入结果，
                        // 上层据此放弃「删除外部文件」的镜像语义，避免误删）
                        val name = scopeFile.name
                        val parentKey = scope.substringBeforeLast('/', "")
                        if (!name.startsWith(".l2s.") && name != ".rikkahub" &&
                            !rules.shouldIgnore(name, parentKey, false)
                        ) {
                            val state = runCatching { fileState(scopeFile, withHash) }.getOrElse { e ->
                                Log.w(TAG, "scanInternal: 文件「$scope」无法读取，已跳过: $e")
                                null
                            }
                            if (state != null) {
                                files[scope] = state
                                onProgress(files.size, UNKNOWN_TOTAL)
                            }
                        }
                    }
                }
            }
        }
        InternalScanResult(files, directories, emptyDirs, physicallyEmptyDirs)
    }

    /**
     * 扫描外部目录（SAF）。与内部扫描共用同一个 [rules] 实例，排除行为完全一致。
     *
     * 单文件熔断：单个子项 length() / listFiles() / 加载 .gitignore 抛异常 → 跳过该项并记录警告。
     *
     * 性能优化（指纹短路 + DocumentFile 缓存）：
     * - 每个目录 1 次 listFiles()，只取 size 元数据，不读取文件内容。
     * - 目录指纹与快照同路径指纹一致 → 该子树整体复用快照文件记录，
     *   但 [SyncFileState.hash] 强制置空，由比对阶段懒计算当前内容 CRC32——
     *   因为指纹的文件子项只代理 size，同尺寸内容变更无法被指纹感知，
     *   只有重新验算内容才能保证 100% 正确。
     * - 指纹不一致 → 继续递归下钻；变更子树内的文件 hash 同样留空，按需懒计算。
     * - 遍历到的所有目录 / 文件 DocumentFile 按路径写入 [docCache]，供对比与执行阶段直接取用。
     *
     * 进度总数（预估 → 修正）：
     * 初始 total = 快照文件数（[SyncSnapshot.files] 大小，立即可得、零成本）；
     * 扫描中每完成一个目录，用「实际子树文件数 − 快照子树文件数」修正 total，
     * 使总数逐渐收敛到真实外部文件数（自底向上累加，逐层去重，避免嵌套目录重复修正）。
     * 无快照时 total 保持 [UNKNOWN_TOTAL]（UI 显示不确定进度）。
     *
     * @param onProgress 每处理一个可见文件或完成一个目录回调一次
     *  (done, total, totalEstimated)：
     *  - done：已扫描文件数（不超过 total，避免估计滞后时显示超 100%）
     *  - total：当前估计总数（无快照时为 [UNKNOWN_TOTAL]）
     *  - totalEstimated：true=仍用快照估计数（UI 显示「预估」）；false=已发生偏差修正（UI 显示「更新」）
     */
    suspend fun scanExternalFast(
        context: Context,
        rootDoc: DocumentFile,
        rules: GitignoreRules,
        snapshot: SyncSnapshot?,
        docCache: DocumentCache? = null,
        onProgress: suspend (done: Int, total: Int, totalEstimated: Boolean) -> Unit = { _, _, _ -> },
        scope: String = "",
    ): ExternalScanResult = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        val snapshotFiles = snapshot?.files.orEmpty()
        val snapshotDirs = snapshot?.directories.orEmpty()
        val files = linkedMapOf<String, SyncFileState>()
        val directories = linkedMapOf<String, DirFingerprint>()
        val emptyDirs = linkedSetOf<String>()
        val physicallyEmptyDirs = linkedSetOf<String>()

        // 快照子树文件数（每个目录路径 → 该子树内可见文件总数），用于逐目录修正估计总数
        val snapshotSubtreeCounts = subtreeFileCounts(snapshot)

        // 估计总数：初始 = 快照文件数；限定范围（scope）时只统计范围内的快照文件；
        // 扫描中逐目录修正；无快照则保持未知
        val scopePrefix = if (scope.isEmpty()) "" else "$scope/"
        var currentTotal = when {
            snapshot == null -> UNKNOWN_TOTAL
            scope.isEmpty() -> snapshotFiles.size
            else -> snapshotFiles.count { it.key.startsWith(scopePrefix) }
        }
        // 是否已发生偏差修正（true 后 UI 文案从「预估」切到「更新」）
        var corrected = false
        // 每个目录已应用的修正量（自底向上去重：祖先目录的修正要扣除子孙已修正的部分）
        val appliedDelta = mutableMapOf<String, Int>()

        /** 上报进度：done 不超过 total，避免估计滞后时进度/文案超界 */
        suspend fun reportProgress() {
            val reportTotal = if (currentTotal >= 0) currentTotal else UNKNOWN_TOTAL
            val reportDone = if (reportTotal >= 0) minOf(files.size, reportTotal) else files.size
            onProgress(reportDone, reportTotal, !corrected)
        }

        /** 返回该目录子树内的可见文件总数（用于判定空目录） */
        suspend fun walk(doc: DocumentFile, parentKey: String): Int {
            currentCoroutineContext().ensureActive()
            runCatching { rules.loadGitignore(doc, parentKey, resolver) }
                .onFailure { e ->
                    Log.w(TAG, "scanExternalFast: 加载「${parentKey.ifBlank { "/" } }/.gitignore」失败，已跳过: $e")
                }
            docCache?.dirs?.put(parentKey, doc)
            val prefix = if (parentKey.isEmpty()) "" else "$parentKey/"
            val entries = mutableListOf<String>()
            var directFileCount = 0
            var subtreeFileCount = 0

            val children = runCatching { doc.listFiles() }.getOrElse { e ->
                Log.w(TAG, "scanExternalFast: 无法列出目录「${parentKey.ifBlank { "/" } }」，已跳过: $e")
                emptyArray()
            } ?: emptyArray()

            for (child in children) {
                currentCoroutineContext().ensureActive()
                val name = child.name ?: continue
                val isDir = runCatching { child.isDirectory }.getOrDefault(false)
                if (rules.shouldIgnore(name, parentKey, isDir)) continue
                val key = "$prefix$name"
                if (isDir) {
                    subtreeFileCount += walk(child, key)
                    directories[key]?.let { entries += "$name:d:${it.childHash}" }
                } else {
                    val size = runCatching { child.length() }.getOrElse { e ->
                        Log.w(TAG, "scanExternalFast: 文件「$key」无法读取，已跳过: $e")
                        -1L
                    }
                    if (size >= 0) {
                        docCache?.files?.put(key, child)
                        val mtime = runCatching { child.lastModified() }.getOrDefault(0L)
                        files[key] = SyncFileState(size = size, hash = "", mtime = mtime)
                        entries += fileEntryDescriptor(name, size, mtime)
                        directFileCount++
                        reportProgress()
                    }
                }
            }
            subtreeFileCount += directFileCount

            val fp = dirFingerprint(entries, directFileCount)
            directories[parentKey] = fp

            // 指纹短路：与快照同路径指纹一致 → 子树整体复用快照记录。
            // 注意：hash 强制置空（不信任快照 hash），比对阶段重新验算内容，避免同尺寸变更漏检。
            // docCache 中已缓存的真实 DocumentFile 保留（指纹一致说明子项未变，文档仍有效）。
            if (snapshotDirs[parentKey] == fp) {
                files.keys.retainAll { !it.startsWith(prefix) }
                snapshotFiles.forEach { (path, state) ->
                    if (path.startsWith(prefix)) files[path] = state.copy(hash = "")
                }
            }

            // 目录完成：用「实际子树数 − 快照子树数」修正估计总数。
            // 由于子树嵌套，祖先目录的修正需扣除子孙目录已修正的部分（appliedDelta 自底向上累积）。
            if (snapshot != null) {
                val snapshotCount = snapshotSubtreeCounts[parentKey]
                val ownDelta = if (snapshotCount == null) subtreeFileCount else subtreeFileCount - snapshotCount
                val childrenApplied = appliedDelta.entries
                    .filter { it.key.startsWith(prefix) }
                    .sumOf { it.value }
                val applied = ownDelta - childrenApplied
                if (applied != 0) {
                    currentTotal += applied
                    corrected = true
                    appliedDelta[parentKey] = applied
                }
            }

            // 目录完成：上报修正后的总数（UI 据此更新「xxx」与「预估/更新」）
            reportProgress()

            // 空目录 = 子树无可见文件（逻辑空），作为结构镜像对象记录
            if (subtreeFileCount == 0 && parentKey.isNotEmpty()) {
                emptyDirs += parentKey
            }
            // 物理真空目录：删除阶段只删得了真空目录，用于 DELETE_DIR 判定
            if (parentKey.isNotEmpty() && children.isEmpty()) {
                physicallyEmptyDirs += parentKey
            }
            return subtreeFileCount
        }

        when {
            scope.isEmpty() -> walk(rootDoc, "")
            else -> {
                val scopeDoc = docCache?.dirs?.get(scope) ?: resolveDocument(rootDoc, scope)
                when {
                    scopeDoc == null -> { /* 外部对应路径不存在：按空目录处理（差异会以 CREATE 呈现） */ }
                    scopeDoc.isDirectory -> {
                        loadAncestorGitignores(resolver, rootDoc, scope, rules, docCache)
                        walk(scopeDoc, scope)
                    }
                    scopeDoc.isFile -> {
                        loadAncestorGitignores(resolver, rootDoc, scope, rules, docCache)
                        val size = runCatching { scopeDoc.length() }.getOrElse { e ->
                            Log.w(TAG, "scanExternalFast: 文件「$scope」无法读取，已跳过: $e")
                            -1L
                        }
                        if (size >= 0) {
                            docCache?.files?.put(scope, scopeDoc)
                            files[scope] = SyncFileState(
                                size = size,
                                hash = "",
                                mtime = runCatching { scopeDoc.lastModified() }.getOrDefault(0L),
                            )
                        }
                    }
                }
            }
        }
        ExternalScanResult(files, directories, emptyDirs, physicallyEmptyDirs)
    }

    /**
     * 从快照目录指纹预计算每棵子树的可见文件总数（key 为目录相对路径，根目录为 ""）。
     * 用于外部扫描的逐目录总数修正；快照缺失或为空返回空 Map。
     * 递归深度与目录树深度一致（实际项目一般 < 50 层，安全）。
     */
    private fun subtreeFileCounts(snapshot: SyncSnapshot?): Map<String, Int> {
        val dirs = snapshot?.directories ?: return emptyMap()
        // 注意：根目录 key 为 ""，其 substringBeforeLast 结果仍是自身，若参与分组会形成自环导致无限递归，
        // 因此必须排除空串（根目录没有父目录，只作为其他目录的父分组键存在）。
        val childrenOf = dirs.keys
            .filter { it.isNotEmpty() }
            .groupBy { it.substringBeforeLast('/', "") }
        val memo = mutableMapOf<String, Int>()
        fun count(path: String): Int = memo.getOrPut(path) {
            val fp = dirs[path] ?: return@getOrPut 0
            fp.fileCount + (childrenOf[path]?.sumOf { count(it) } ?: 0)
        }
        dirs.keys.forEach { count(it) }
        return memo
    }

    /**
     * 仅遍历外部目录树加载 .gitignore 规则（不收集文件/指纹/空目录），
     * 供同步执行前复用与导入/预览完全一致的排除逻辑。
     * 若已持有 [docCache]（预览阶段扫描填充），直接遍历缓存，不再走 SAF 逐层 findFile。
     */
    fun loadGitignoreTree(
        context: Context,
        rootDoc: DocumentFile,
        rules: GitignoreRules,
        docCache: DocumentCache? = null,
    ) {
        val resolver = context.contentResolver
        if (docCache != null) {
            docCache.dirs.forEach { (key, doc) ->
                runCatching { rules.loadGitignore(doc, key, resolver) }
                    .onFailure { e ->
                        Log.w(TAG, "loadGitignoreTree: 加载「${key.ifBlank { "/" } }/.gitignore」失败，已跳过: $e")
                    }
            }
            return
        }
        rules.loadGitignore(rootDoc, "", resolver)

        fun walk(doc: DocumentFile, parentKey: String) {
            doc.listFiles().orEmpty().forEach { child ->
                val name = child.name ?: return@forEach
                if (!child.isDirectory) return@forEach
                if (rules.shouldIgnore(name, parentKey, true)) return@forEach
                val key = if (parentKey.isEmpty()) name else "$parentKey/$name"
                rules.loadGitignore(child, key, resolver)
                walk(child, key)
            }
        }

        walk(rootDoc, "")
    }

    /**
     * 范围扫描前，把 scope 祖先目录链上的 .gitignore 加载进规则（由根目录到 scope 父目录），
     * 保证范围之外的祖先规则（如项目根的 `build/`）对范围内的内容仍然生效；
     * 顺带把这些祖先目录写入 [docCache]，供执行阶段复用。
     */
    private fun loadAncestorGitignores(
        resolver: ContentResolver,
        rootDoc: DocumentFile,
        scope: String,
        rules: GitignoreRules,
        docCache: DocumentCache?,
    ) {
        runCatching { rules.loadGitignore(rootDoc, "", resolver) }
            .onFailure { e ->
                Log.w(TAG, "loadAncestorGitignores: 加载根 .gitignore 失败，已跳过: $e")
            }
        docCache?.dirs?.put("", rootDoc)
        val parentPath = scope.substringBeforeLast('/', "")
        var current = rootDoc
        var key = ""
        for (seg in parentPath.split('/')) {
            if (seg.isEmpty()) continue
            key = if (key.isEmpty()) seg else "$key/$seg"
            val cached = docCache?.dirs?.get(key)
            val next = cached ?: current.findFile(seg)
            if (next == null || !next.isDirectory) return
            if (cached == null) docCache?.dirs?.put(key, next)
            runCatching { rules.loadGitignore(next, key, resolver) }
                .onFailure { e ->
                    Log.w(TAG, "loadAncestorGitignores: 加载「$key/.gitignore」失败，已跳过: $e")
                }
            current = next
        }
    }

    /**
     * 遍历本地目录树加载 .gitignore（与 SAF 侧 [loadGitignoreTree] 同构），
     * 用于「工作区内容 → SAF」的目录导出：排除行为与导入/同步保持同一套规则。
     */
    fun loadLocalGitignoreTree(
        filesDir: File,
        syncRoot: String,
        rules: GitignoreRules,
    ) {
        val root = File(filesDir, syncRoot)
        if (!root.isDirectory) return
        fun walk(dir: File, parentKey: String) {
            rules.loadGitignore(dir, parentKey)
            dir.listFiles().orEmpty().forEach { child ->
                if (!child.isDirectory) return@forEach
                val name = runCatching { child.name }.getOrNull() ?: return@forEach
                if (name.startsWith(".l2s.") || name == ".rikkahub") return@forEach
                if (rules.shouldIgnore(name, parentKey, true)) return@forEach
                val key = if (parentKey.isEmpty()) name else "$parentKey/$name"
                walk(child, key)
            }
        }
        walk(root, "")
    }

    /**
     * 直接对比 A（内部当前）与 C（外部当前），生成预览项（不执行写入）。
     * 快照不参与操作类型判断。
     *
     * 双模式：
     * - [SyncCheckMode.FAST]（轻量）：只比对存在性与文件尺寸。
     *   一边有一边没有 → CREATE / DELETE；两边都有但尺寸不同 → MODIFY；
     *   两边都有且尺寸相同 → 直接视为相同，无操作。
     * - [SyncCheckMode.ACCURATE]（准确）：尺寸相同的文件并发批量计算外部侧 CRC32
     *   （[HASH_CONCURRENCY] 个协程一批，每批回调一次 [onHashProgress]），**内容为准**，
     *   与 mtime 无关 —— 只有时间戳变化、内容未变的不算出项（避免无谓同步）。
     *   内容读不到（SAF 读取失败等）时才退到 mtime 兜底：mtime 不同 → 判「修改」；
     *   mtime 也一致 → 暂按未变化处理。**两种情形都写入应用日志页，不再静默。**
     *
     * 空目录镜像采用 rsync --delete + 忽略排除 语义（[mirrorDirItems]）：
     * 目录存在性由两侧扫描的 directories 判定，与“是否为空”无关；
     * 空目录只在创建侧需要显式 CREATE_DIR（非空目录由文件写入 mkdirs 顺带创建），
     * 删除仅针对权威侧完全没有的“野目录”，且该目录必须物理真空。
     *
     * @param invert true = 导入覆盖方向（源为 C 侧 external、目标为 A 侧 internal）：
     * CREATE/DELETE 语义反转（A 无 C 有 → 写入 A；C 无 A 有 → 删除 A；目录同理）。
     * 内容比对（ACCURATE）不受影响：A 侧 hash 由调用方预计算（withHash=true），C 侧从 rootDoc 现算。
     */
    suspend fun computePreview(
        context: Context,
        rootDoc: DocumentFile,
        internalScan: InternalScanResult,
        externalScan: ExternalScanResult,
        mode: SyncCheckMode = SyncCheckMode.ACCURATE,
        docCache: DocumentCache? = null,
        onHashProgress: suspend (done: Int, total: Int) -> Unit = { _, _ -> },
        invert: Boolean = false,
    ): List<SyncPreviewItem> = withContext(Dispatchers.IO) {
        val internal = internalScan.files
        val external = externalScan.files
        val items = mutableListOf<SyncPreviewItem>()
        // 存在性 + 尺寸差异（两种模式都走这一遍）
        val sameSizePaths = mutableListOf<String>()
        for (path in internal.keys + external.keys) {
            currentCoroutineContext().ensureActive()
            val a = internal[path]
            val c = external[path]
            when {
                a == null -> items += SyncPreviewItem(
                    type = if (invert) SyncPreviewType.CREATE else SyncPreviewType.DELETE,
                    path = path,
                    sizeHint = c?.size?.fileSizeToString() ?: "",
                )

                c == null -> items += SyncPreviewItem(
                    type = if (invert) SyncPreviewType.DELETE else SyncPreviewType.CREATE,
                    path = path,
                    sizeHint = a.size.fileSizeToString(),
                )

                a.size != c.size -> items += SyncPreviewItem(
                    type = SyncPreviewType.MODIFY,
                    path = path,
                    sizeHint = a.size.fileSizeToString(),
                )

                // 尺寸相同：快速模式视为相同；准确模式再比对内容（内容为准，不看 mtime）
                else -> sameSizePaths += path
            }
        }
        if (mode == SyncCheckMode.ACCURATE && sameSizePaths.isNotEmpty()) {
            val cHashes = hashExternalFiles(context, rootDoc, sameSizePaths, docCache, onHashProgress)
            for ((index, path) in sameSizePaths.withIndex()) {
                currentCoroutineContext().ensureActive()
                val a = internal[path] ?: continue
                val cHash = cHashes[index]
                if (cHash == null) {
                    // 内容读取失败 → 无法证明两侧一致，此时才退到 mtime 兜底判据：
                    // - 两侧 mtime（秒级）不同 → 判「修改」（重签/重编的典型情形，不能漏）
                    // - mtime 也一致/不可用 → 暂按未变化处理，但一定要留下日志（不再静默）
                    // 内容能读到时就一律以内容为准，绝不因为"时间戳变了"就判修改（无谓同步）。
                    val c = external[path]
                    if (c != null && mtimeSaysModified(a, c)) {
                        val msg = "computePreview: 文件「$path」内容未能校验，且 mtime 不同 → 按「修改」处理"
                        Log.w(TAG, msg)
                        Logging.log(TAG, msg)
                        items += SyncPreviewItem(
                            type = SyncPreviewType.MODIFY,
                            path = path,
                            sizeHint = a.size.fileSizeToString(),
                        )
                    } else {
                        val msg = "computePreview: 文件「$path」内容未能校验，mtime 亦一致 → 暂按未变化处理"
                        Log.w(TAG, msg)
                        Logging.log(TAG, msg)
                    }
                    continue
                }
                if (a.hash != cHash) {
                    items += SyncPreviewItem(
                        type = SyncPreviewType.MODIFY,
                        path = path,
                        sizeHint = a.size.fileSizeToString(),
                    )
                }
            }
        }
        // 目录镜像（rsync --delete + 忽略排除），语义见 mirrorDirItems
        items += mirrorDirItems(internalScan, externalScan, invert)
        // DELETE_DIR 若与「将要写入的路径」矛盾（本地空目录将被 CREATE/CREATE_DIR/MODIFY 重建）
        // 则剔除：写入阶段会 mkdirs 补齐父目录链，保留只会让预览自相矛盾
        // （如「新增 a/x 的同时删除 a/」）。
        filterContradictoryDirDeletes(items)
            .sortedWith(compareBy({ it.type.ordinal }, { it.path }))
    }

    /**
     * rsync --delete + 忽略排除 语义下的目录镜像操作：
     * - 空目录是结构对象：创建侧存在“逻辑空目录”（[InternalScanResult.emptyDirs] /
     *   [ExternalScanResult.emptyDirs]，含仅被忽略内容的目录）而目标侧没有该目录时 → CREATE_DIR；
     *   非空目录由文件写入 mkdirs 顺带创建，不在此列。
     * - 删除仅针对创建侧（权威侧）完全没有、目标侧多余的“野目录”，且目标侧该目录必须物理真空
     *   （[physicallyEmptyDirs]）：否则目录含被忽略内容删不掉，会产生「预览反复显示删除但永不执行」的幽灵项。
     *
     * @param invert true = 导入覆盖（在 internal 侧创建/删除，external 为权威）；
     *               false = 同步（在 external 侧创建/删除，internal 为权威）
     */
    internal fun mirrorDirItems(
        internalScan: InternalScanResult,
        externalScan: ExternalScanResult,
        invert: Boolean,
    ): List<SyncPreviewItem> {
        val internalAll = internalScan.directories.keys
        val externalAll = externalScan.directories.keys
        val result = mutableListOf<SyncPreviewItem>()
        if (invert) {
            for (dir in externalScan.emptyDirs - internalAll) {
                result += SyncPreviewItem(type = SyncPreviewType.CREATE_DIR, path = dir)
            }
            for (dir in (internalAll - externalAll).intersect(internalScan.physicallyEmptyDirs)) {
                result += SyncPreviewItem(type = SyncPreviewType.DELETE_DIR, path = dir)
            }
        } else {
            for (dir in internalScan.emptyDirs - externalAll) {
                result += SyncPreviewItem(type = SyncPreviewType.CREATE_DIR, path = dir)
            }
            for (dir in (externalAll - internalAll).intersect(externalScan.physicallyEmptyDirs)) {
                result += SyncPreviewItem(type = SyncPreviewType.DELETE_DIR, path = dir)
            }
        }
        return result
    }

    /**
     * 剔除与「将要写入的路径」矛盾的 DELETE_DIR：
     * 目标目录会被 CREATE / CREATE_DIR / MODIFY 重建（写入阶段 mkdirs 补齐父链），
     * 保留这类 DELETE_DIR 会产生自相矛盾的预览。
     */
    internal fun filterContradictoryDirDeletes(items: List<SyncPreviewItem>): List<SyncPreviewItem> {
        val repopulating = items.filter {
            it.type == SyncPreviewType.CREATE ||
                it.type == SyncPreviewType.MODIFY ||
                it.type == SyncPreviewType.CREATE_DIR
        }
        if (repopulating.isEmpty()) return items
        return items.filterNot { item ->
            item.type == SyncPreviewType.DELETE_DIR &&
                repopulating.any { it.path == item.path || it.path.startsWith("${item.path}/") }
        }
    }

    /**
     * 执行同步写入。先删后写：
     * 1. 所有 DELETE（文件先删，目录自下而上清理空目录，含两遍兜底重试）
     * 2. 所有 CREATE/MODIFY（目录自上而下创建，文件通过 ContentResolver 写入）
     *
     * 复用 [docCache]（预览阶段扫描填充）定位文件与目录，避免 SAF 逐层 findFile 重复查询；
     * 缓存缺失时回退 [resolveDocument]。
     *
     * 删除阶段单文件容错：删除失败只跳过并记录警告（空目录删除失败最后统一再扫一遍）；
     * 写入阶段失败保持致命（数据完整性，失败后不更新快照，下次同步重试）。
     */
    suspend fun execute(
        context: Context,
        rootDoc: DocumentFile,
        preview: List<SyncPreviewItem>,
        syncRoot: String,
        repository: WorkspaceRepository,
        id: String,
        docCache: DocumentCache? = null,
        onProgress: (done: Int, total: Int) -> Unit,
    ) = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        val total = preview.size
        var done = 0
        fun tick() {
            done++
            onProgress(done, total)
        }

        // ---- 阶段 1：DELETE（文件后目录，自下而上）----
        val fileDeletes = preview.filter { it.type == SyncPreviewType.DELETE }
        val dirDeletes = preview.filter { it.type == SyncPreviewType.DELETE_DIR }
        val touchedDirs = mutableSetOf<String>()
        for (item in fileDeletes.sortedByDescending { it.path.count { c -> c == '/' } }) {
            currentCoroutineContext().ensureActive()
            val doc = docCache?.files?.get(item.path) ?: resolveDocument(rootDoc, item.path)
            if (doc != null && doc.isFile) {
                runCatching { doc.delete() }
                    .onSuccess { touchedDirs += item.path.substringBeforeLast('/', "") }
                    .onFailure { e ->
                        Log.w(TAG, "execute: 删除文件「${item.path}」失败，已跳过: $e")
                    }
            }
            tick()
        }
        // 删除后清理空目录（自下而上，避免目录非空删不掉；含被忽略内容的目录不会被删）
        // 注意：顶层文件（如 README.md）的 parent 是空字符串，必须过滤掉，
        // 否则 resolveDocument(rootDoc, "") 会返回 rootDoc 本身，误删整个外部根目录。
        // SAF 上 listFiles() 可能有缓存延迟：第一遍删不掉的（报非空）先跳过，
        // 最后统一再扫一遍残余空目录兜底。
        cleanupEmptyDirs(
            rootDoc = rootDoc,
            candidates = touchedDirs.filter { it.isNotBlank() } + dirDeletes.map { it.path },
            docCache = docCache,
        )
        for (item in dirDeletes.sortedByDescending { it.path.count { c -> c == '/' } }) {
            currentCoroutineContext().ensureActive()
            tick()
        }

        // ---- 阶段 2：CREATE / MODIFY（目录自上而下，文件写入）----
        val writes = preview
            .filter { it.type == SyncPreviewType.CREATE || it.type == SyncPreviewType.MODIFY }
            .sortedBy { it.path }
        for (item in writes) {
            currentCoroutineContext().ensureActive()
            val segments = item.path.split('/')
            val name = segments.last()
            val parent = ensureDocumentDir(rootDoc, segments.dropLast(1), docCache)
                ?: throw WorkspaceSyncException(WorkspaceSyncFailureReason.CREATE_DIR_FAILED, item.path)
            val existing = docCache?.files?.get(item.path) ?: parent.findFile(name)
            val fileDoc = if (existing != null && existing.isFile) {
                existing
            } else {
                parent.createFile(mimeFor(name), name) ?: throw WorkspaceSyncException(WorkspaceSyncFailureReason.CREATE_FILE_FAILED, item.path)
            }
            if (existing == null) {
                docCache?.files?.put(item.path, fileDoc)
            }
            val out = resolver.openOutputStream(fileDoc.uri, "wt")
                ?: throw WorkspaceSyncException(WorkspaceSyncFailureReason.OPEN_STREAM_FAILED, item.path)
            // 内部文件位于 files/<syncRoot>/<rel>，读取时补回 syncRoot 前缀
            repository.exportFile(id, WorkspaceStorageArea.FILES, "$syncRoot/${item.path}", out)
            tick()
        }
        // 显式 CREATE_DIR（先建浅层目录，自上而下创建目录链；已由写入阶段建好的直接命中缓存）
        val dirCreates = preview
            .filter { it.type == SyncPreviewType.CREATE_DIR }
            .sortedBy { it.path.count { c -> c == '/' } }
        for (item in dirCreates) {
            currentCoroutineContext().ensureActive()
            ensureDocumentDir(rootDoc, item.path.split('/'), docCache)
                ?: throw WorkspaceSyncException(WorkspaceSyncFailureReason.CREATE_DIR_FAILED, item.path)
            tick()
        }
    }

    /**
     * 把「导入覆盖」预览应用到本地目录（方向与 [execute] 相反：从 SAF 源读取、写入本地）。
     *
     * 适用于目录覆盖导入（源目录为 SAF tree，目标为工作区本地目录）：
     * - DELETE：删除本地多余文件（目标有、源没有）
     * - DELETE_DIR：自下而上清理本地空目录
     * - CREATE / MODIFY：从源 SAF 读取内容写入本地
     * - CREATE_DIR：创建本地目录
     *
     * 排除规则在扫描阶段已剪枝，此处不重复判断；被忽略内容所在目录因仍有文件而不为空，
     * 天然不会被 DELETE_DIR 清理。
     */
    suspend fun executeImportToLocal(
        context: Context,
        rootDoc: DocumentFile,
        preview: List<SyncPreviewItem>,
        localRoot: File,
        docCache: DocumentCache? = null,
        onProgress: (done: Int, total: Int) -> Unit,
    ) = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        val total = preview.size
        var done = 0
        fun tick() {
            done++
            onProgress(done, total)
        }

        // ---- 阶段 1：DELETE 本地文件（先删文件，再自下而上清理空目录）----
        val fileDeletes = preview.filter { it.type == SyncPreviewType.DELETE }
        val dirDeletes = preview.filter { it.type == SyncPreviewType.DELETE_DIR }
        val touchedDirs = mutableSetOf<String>()
        for (item in fileDeletes.sortedByDescending { it.path.count { c -> c == '/' } }) {
            currentCoroutineContext().ensureActive()
            val file = File(localRoot, item.path)
            if (file.isFile && file.delete()) {
                touchedDirs += item.path.substringBeforeLast('/', "")
            }
            tick()
        }
        // 清理空目录（自下而上，两遍兜底：目录可能因 SAF/list 延迟或嵌套删不干净）
        val dirCandidates = (touchedDirs + dirDeletes.map { it.path })
            .filter { it.isNotBlank() }
            .sortedByDescending { it.count { c -> c == '/' } }
        for (pass in 0 until 2) {
            var changed = false
            for (dirPath in dirCandidates) {
                currentCoroutineContext().ensureActive()
                val dir = File(localRoot, dirPath)
                if (!dir.isDirectory) continue
                val empty = dir.listFiles()?.isEmpty() != false
                if (empty && dir.delete()) {
                    changed = true
                }
            }
            if (!changed) break
        }
        for (item in dirDeletes) {
            tick()
        }

        // ---- 阶段 2：CREATE / MODIFY（从源 SAF 读取内容写入本地）----
        val writes = preview
            .filter { it.type == SyncPreviewType.CREATE || it.type == SyncPreviewType.MODIFY }
            .sortedBy { it.path }
        for (item in writes) {
            currentCoroutineContext().ensureActive()
            val doc = docCache?.files?.get(item.path) ?: resolveDocument(rootDoc, item.path)
            if (doc == null || !doc.isFile) {
                throw WorkspaceSyncException(WorkspaceSyncFailureReason.SOURCE_MISSING, item.path)
            }
            val target = File(localRoot, item.path)
            target.parentFile?.mkdirs()
            val input = resolver.openInputStream(doc.uri)
                ?: throw WorkspaceSyncException(WorkspaceSyncFailureReason.READ_SOURCE_FAILED, item.path)
            input.use { stream ->
                target.outputStream().use { stream.copyTo(it) }
            }
            tick()
        }

        // ---- 阶段 3：CREATE_DIR（mkdirs 自动补齐父级目录链）----
        for (item in preview.filter { it.type == SyncPreviewType.CREATE_DIR }) {
            currentCoroutineContext().ensureActive()
            File(localRoot, item.path).mkdirs()
            tick()
        }
    }

    // ---- 内部辅助 ----

    private fun fileState(f: File, withHash: Boolean): SyncFileState = SyncFileState(
        size = f.length(),
        hash = if (withHash) f.inputStream().use { crc32Hex(it) } else "",
        mtime = f.lastModified(),
    )

    /**
     * 目录指纹里的文件子项描述符。
     *
     * mtime 必须参与：否则「尺寸相同、mtime 变了」的文件不会改变指纹，
     * 指纹短路会把旧状态（含旧 mtime）整棵复用，这类变更就永远发现不了。
     * mtime 取秒级，容忍 SAF 提供方与本地文件系统的时间精度差异。
     */
    internal fun fileEntryDescriptor(name: String, size: Long, mtime: Long): String =
        "$name:f:$size:${mtime / 1000}"

    /**
     * 「快速检查」的 mtime 判据（等价 rsync 默认的 size+mtime）：两侧 mtime 都可用且秒级不同 → 已修改。
     *
     * 任一侧时间不可用（0，例如部分 SAF 提供方不返回 LAST_MODIFIED，或本地文件系统不支持）时
     * 不据此判定，交回内容校验兜底。秒级比较用于容忍 SAF 与本地文件系统的时间精度差异。
     */
    internal fun mtimeSaysModified(a: SyncFileState, c: SyncFileState): Boolean =
        a.mtime > 0 && c.mtime > 0 && a.mtime / 1000 != c.mtime / 1000

    private fun dirFingerprint(entries: List<String>, fileCount: Int): DirFingerprint =
        DirFingerprint(
            childHash = crc32Hex(entries.sorted().joinToString("\n").byteInputStream()),
            fileCount = fileCount,
        )

    /**
     * 并发批量计算外部文件 CRC32（[HASH_CONCURRENCY] 个协程一批，每批回调一次进度）。
     * 单个文件失败返回 null（上层跳过该文件），不中断整批。
     */
    private suspend fun hashExternalFiles(
        context: Context,
        rootDoc: DocumentFile,
        paths: List<String>,
        docCache: DocumentCache?,
        onHashProgress: suspend (done: Int, total: Int) -> Unit,
    ): List<String?> {
        val results = arrayOfNulls<String>(paths.size)
        var emitted = 0
        for (chunk in paths.chunked(HASH_CONCURRENCY)) {
            currentCoroutineContext().ensureActive()
            val base = emitted
            val deferred = coroutineScope {
                chunk.mapIndexed { _, path ->
                    async {
                        runCatching { resolveExternalHash(context, rootDoc, path, docCache) }
                            .getOrElse { e ->
                                Log.w(TAG, "computePreview: 文件「$path」内容校验失败，已跳过: $e")
                                null
                            }
                    }
                }
            }
            for (indexInChunk in deferred.indices) {
                results[base + indexInChunk] = deferred[indexInChunk].await()
            }
            // 失败项按序重试一次：并发 16 条 SAF 流在真机上容易打爆提供方句柄/带宽，
            // 大文件往往正是在这一批里失败；顺序重试通常能成功。
            // 仍失败则由上层按「修改」处理（绝不静默当作无变化），并把原因写进应用日志页。
            for (indexInChunk in deferred.indices) {
                val slot = base + indexInChunk
                if (results[slot] != null) continue
                val path = paths[slot]
                results[slot] = runCatching { resolveExternalHash(context, rootDoc, path, docCache) }
                    .getOrElse { e ->
                        val msg = "computePreview: 文件「$path」内容校验失败：${e.message ?: e.javaClass.simpleName}"
                        Log.w(TAG, msg, e)
                        Logging.log(TAG, msg)
                        null
                    }
            }
            emitted += chunk.size
            onHashProgress(emitted, paths.size)
        }
        return results.toList()
    }

    /** 懒加载外部文件 hash（仅在 size 相同且需比对内容时调用）；失败返回 null */
    private fun resolveExternalHash(
        context: Context,
        rootDoc: DocumentFile,
        path: String,
        docCache: DocumentCache? = null,
    ): String? {
        val doc = docCache?.files?.get(path) ?: resolveDocument(rootDoc, path)
        if (doc == null || !doc.isFile) return null
        val stream = context.contentResolver.openInputStream(doc.uri) ?: return null
        return stream.use { crc32Hex(it) }
    }

    private fun crc32Hex(input: InputStream): String {
        val crc = CRC32()
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            crc.update(buf, 0, n)
        }
        return crc.value.toString(16)
    }

    private fun resolveDocument(root: DocumentFile, path: String): DocumentFile? {
        var current = root
        for (seg in path.split('/')) {
            if (seg.isEmpty()) continue
            current = current.findFile(seg) ?: return null
        }
        return current
    }

    /** 定位（并可按需创建）目录链；优先命中 [docCache]，新建目录同步写入缓存 */
    private fun ensureDocumentDir(
        root: DocumentFile,
        segments: List<String>,
        docCache: DocumentCache?,
    ): DocumentFile? {
        var current = root
        var path = ""
        for (seg in segments) {
            if (seg.isEmpty()) continue
            path = if (path.isEmpty()) seg else "$path/$seg"
            val cached = docCache?.dirs?.get(path)
            current = cached
                ?: current.findFile(seg)
                ?: current.createDirectory(seg)
                ?: return null
            if (cached == null) {
                docCache?.dirs?.put(path, current)
            }
        }
        return current
    }

    /**
     * 清理空目录（自下而上）。SAF 上 listFiles() 可能有缓存延迟，
     * 第一遍删不掉的先跳过，最后统一再扫一遍残余空目录兜底。
     */
    private fun cleanupEmptyDirs(
        rootDoc: DocumentFile,
        candidates: Collection<String>,
        docCache: DocumentCache?,
    ) {
        val ordered = candidates
            .filter { it.isNotBlank() }
            .sortedByDescending { it.count { c -> c == '/' } }
        for (pass in 0 until 2) {
            var changed = false
            for (dirPath in ordered) {
                val dir = docCache?.dirs?.get(dirPath) ?: resolveDocument(rootDoc, dirPath) ?: continue
                if (dir.uri == rootDoc.uri || !dir.isDirectory) continue
                val empty = runCatching { dir.listFiles()?.isEmpty() != false }.getOrDefault(false)
                if (empty && runCatching { dir.delete() }.getOrDefault(false)) {
                    docCache?.dirs?.remove(dirPath)
                    changed = true
                }
            }
            if (!changed) break
        }
    }

    private fun mimeFor(name: String): String =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
            ?: "application/octet-stream"
}
