package me.rerere.rikkahub.ui.pages.setting

import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.Icon
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.rerere.ai.util.ImageCompressionConfig
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Idea
import me.rerere.hugeicons.stroke.ImageUpload
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.prompts.DEFAULT_REASONING_TRANSLATE_SEPARATOR
import me.rerere.rikkahub.data.datastore.ReasoningTranslateFallbackMode
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.ManagedTextField
import me.rerere.rikkahub.ui.components.ui.rememberSyncedTextFieldState
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.utils.plus
import org.koin.androidx.compose.koinViewModel

@Composable
fun SettingPreferencesExperimentalPage(vm: SettingVM = koinViewModel()) {
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val settings by vm.settings.collectAsStateWithLifecycle()
    val focusManager = LocalFocusManager.current

    // 最大边长失焦校验是否未通过（决定红框与红字）。
    // item 的 supportingContent 与 trailingContent 是两个独立的组合作用域，
    // 状态放在页面级才能被两者同时引用。
    var dimensionInputInvalid by remember { mutableStateOf(false) }


    // 页面打开时同步一次。占位设置（init = true，DataStore 还没加载完）里是默认值，
    // 写进内存配置会和已存设置不一致，所以等真设置到位后再同步
    LaunchedEffect(settings.init) {
        if (settings.init) return@LaunchedEffect
        ImageCompressionConfig.enabled = settings.enableImageCompression
        ImageCompressionConfig.maxDimension = settings.imageMaxDimension
    }

    Scaffold(
        topBar = {
            LargeFlexibleTopAppBar(
                title = { Text(stringResource(R.string.setting_page_preferences_experimental)) },
                navigationIcon = { BackButton() },
                scrollBehavior = scrollBehavior,
                colors = CustomColors.topBarColors
            )
        },
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = CustomColors.topBarColors.containerColor
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .imePadding()
                .pointerInput(Unit) {
                    detectTapGestures(onTap = {
                        focusManager.clearFocus()
                    })
                },
            contentPadding = innerPadding + PaddingValues(8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item {
                CardGroup(
                    modifier = Modifier.padding(horizontal = 8.dp),
                    title = { Text(stringResource(R.string.image_compression_title)) },
                ) {
                    item(
                        leadingContent = { HeadlineAlignedIcon(HugeIcons.ImageUpload, ImageIconOffset) },
                        headlineContent = { Text(stringResource(R.string.image_compression_enable)) },
                        supportingContent = { Text(stringResource(R.string.image_compression_desc)) },
                        trailingContent = {
                            Switch(
                                checked = settings.enableImageCompression,
                                onCheckedChange = { checked ->
                                    ImageCompressionConfig.enabled = checked
                                    vm.updateSettings(settings.copy(enableImageCompression = checked))
                                }
                            )
                        }
                    )
                    if (settings.enableImageCompression) {
                        item(
                            leadingContent = { HeadlineAlignedIcon(HugeIcons.ImageUpload, ImageIconOffset) },
                            headlineContent = { Text(stringResource(R.string.image_compression_max_dimension)) },
                            supportingContent = {
                                // 沿用原来那行范围说明的槽位：合法时是灰色说明，失焦校验未通过时换成红字。
                                // 同一行槽位 + maxLines = 1，所以红字出现或消失都不会顶动上下布局。
                                Text(
                                    text = stringResource(
                                        if (dimensionInputInvalid) {
                                            R.string.image_compression_max_dimension_invalid
                                        } else {
                                            R.string.image_compression_range
                                        }
                                    ),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    color = if (dimensionInputInvalid) {
                                        MaterialTheme.colorScheme.error
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                )
                            },
                            trailingContent = {
                                // 占位设置（DataStore 未加载完）阶段不建输入框：占位设置里的值是默认 2048，
                                // 草稿一旦被它填满，真正的值就再也同步不进来
                                if (!settings.init) {
                                    ManagedTextField(
                                        state = rememberSyncedTextFieldState(
                                            settings.imageMaxDimension.toString()
                                        ),
                                        modifier = Modifier
                                            .width(110.dp)
                                            .onFocusChanged { focusState ->
                                                // 重新聚焦即清掉上一次的提示：输入过程中不闪红
                                                if (focusState.isFocused) dimensionInputInvalid = false
                                            },
                                        singleLine = true,
                                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                        // 非法只标红，不落库，也绝不悄悄改回旧值
                                        isError = dimensionInputInvalid,
                                        persistDebounceMs = 250,
                                        // 校验放在失焦：返回 null 是不让组件把文案画在这个 110dp 框下面，
                                        // 文案统一交给上面的 supportingContent 显示
                                        validateOnBlur = { raw ->
                                            dimensionInputInvalid = !isValidMaxDimension(raw)
                                            null
                                        },
                                        onPersist = { raw ->
                                            // 只有合法值才落库，输入过程中的半截数字（如 "1"）不动设置
                                            val number = raw.toIntOrNull()
                                            if (number != null && number in IMAGE_MAX_DIMENSION_RANGE &&
                                                number != settings.imageMaxDimension
                                            ) {
                                                ImageCompressionConfig.maxDimension = number
                                                vm.updateSettings(settings.copy(imageMaxDimension = number))
                                            }
                                        },
                                    )
                                }
                            },
                        )
                    }
                }
            }
            item {
                CardGroup(
                    modifier = Modifier.padding(horizontal = 8.dp),
                    title = { Text(stringResource(R.string.reasoning_translate_title)) },
                ) {
                    // 显示方式：并入第一条（模式 A）
                    item(
                        leadingContent = { HeadlineAlignedIcon(HugeIcons.Idea, BulbIconOffset) },
                        headlineContent = { Text(stringResource(R.string.reasoning_translate_mode_a)) },
                        supportingContent = { Text(stringResource(R.string.reasoning_translate_mode_a_desc)) },
                        trailingContent = {
                            Switch(
                                checked = settings.reasoningTranslateFallbackMode == ReasoningTranslateFallbackMode.FIRST,
                                onCheckedChange = { checked ->
                                    if (checked) {
                                        vm.updateSettings(settings.copy(reasoningTranslateFallbackMode = ReasoningTranslateFallbackMode.FIRST))
                                    }
                                }
                            )
                        }
                    )
                    // 显示方式：按卡片拆分（模式 B）
                    item(
                        leadingContent = { HeadlineAlignedIcon(HugeIcons.Idea, BulbIconOffset) },
                        headlineContent = { Text(stringResource(R.string.reasoning_translate_mode_b)) },
                        supportingContent = { Text(stringResource(R.string.reasoning_translate_mode_b_desc)) },
                        trailingContent = {
                            Switch(
                                checked = settings.reasoningTranslateFallbackMode == ReasoningTranslateFallbackMode.EVEN,
                                onCheckedChange = { checked ->
                                    if (checked) {
                                        vm.updateSettings(settings.copy(reasoningTranslateFallbackMode = ReasoningTranslateFallbackMode.EVEN))
                                    }
                                }
                            )
                        }
                    )
                    // 发送方式：打包 / 逐条（标题 + 描述在上，选项居中在下，仿同步扫描样式）
                    item(
                        leadingContent = { HeadlineAlignedIcon(HugeIcons.Idea, BulbIconOffset) },
                        headlineContent = { Text(stringResource(R.string.reasoning_translate_send_mode)) },
                        supportingContent = {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(
                                    text = stringResource(R.string.reasoning_translate_send_separately_desc),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                val enabled = settings.reasoningTranslateFallbackMode == ReasoningTranslateFallbackMode.EVEN
                                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                                    SegmentedButton(
                                        selected = !settings.reasoningTranslateSendSeparately,
                                        onClick = {
                                            if (enabled) vm.updateSettings(settings.copy(reasoningTranslateSendSeparately = false))
                                        },
                                        shape = SegmentedButtonDefaults.itemShape(0, 2),
                                        enabled = enabled,
                                    ) { Text(stringResource(R.string.reasoning_translate_send_bundled)) }
                                    SegmentedButton(
                                        selected = settings.reasoningTranslateSendSeparately,
                                        onClick = {
                                            if (enabled) vm.updateSettings(settings.copy(reasoningTranslateSendSeparately = true))
                                        },
                                        shape = SegmentedButtonDefaults.itemShape(1, 2),
                                        enabled = enabled,
                                    ) { Text(stringResource(R.string.reasoning_translate_send_separately)) }
                                }
                            }
                        },
                    )
                    // 分隔符：只填中间标记（统一走 ManagedTextField，输入防抖持久化）
                    item(
                        leadingContent = { HeadlineAlignedIcon(HugeIcons.Idea, BulbIconOffset) },
                        headlineContent = { Text(stringResource(R.string.reasoning_translate_separator)) },
                        supportingContent = {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(
                                    text = stringResource(R.string.reasoning_translate_separator_desc),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                // 占位设置阶段不建输入框，理由同上面的最大边长输入框
                                if (!settings.init) {
                                    val separatorState = rememberSyncedTextFieldState(
                                        settings.reasoningTranslateSeparator.trim('\n')
                                    )
                                    ManagedTextField(
                                        state = separatorState,
                                        modifier = Modifier.fillMaxWidth(),
                                        singleLine = true,
                                        persistDebounceMs = 250,
                                        onPersist = { raw ->
                                            // 只存中间标记：去掉首尾空行；空值原样存空串，
                                            // 发送时由 ChatService 的 ifBlank 回落内置默认值。
                                            // 不在这里把空值换成默认值：那样 rememberSyncedTextFieldState 会在
                                            // 防抖落库之后用默认值回填草稿，用户清空后接着打字会接在默认标记后面
                                            val value = raw.trim('\n')
                                            if (value != settings.reasoningTranslateSeparator.trim('\n')) {
                                                vm.updateSettings(
                                                    settings.copy(reasoningTranslateSeparator = value)
                                                )
                                            }
                                        },
                                    )
                                    TextButton(onClick = {
                                        // 直接把默认值写入本地草稿并持久化（不走“先清空”，避免空串防抖把默认值覆盖掉）
                                        separatorState.setTextAndPlaceCursorAtEnd(
                                            DEFAULT_REASONING_TRANSLATE_SEPARATOR.trim('\n')
                                        )
                                        vm.updateSettings(
                                            settings.copy(
                                                reasoningTranslateSeparator =
                                                    DEFAULT_REASONING_TRANSLATE_SEPARATOR.trim('\n')
                                            )
                                        )
                                    }) {
                                        Text(stringResource(R.string.setting_model_page_reset_to_default))
                                    }
                                }
                            }
                        },
                    )
                    // 展开范围
                    item(
                        leadingContent = { HeadlineAlignedIcon(HugeIcons.Idea, BulbIconOffset) },
                        headlineContent = { Text(stringResource(R.string.reasoning_translate_expand_all)) },
                        supportingContent = { Text(stringResource(R.string.reasoning_translate_expand_all_desc)) },
                        trailingContent = {
                            Switch(
                                checked = settings.reasoningTranslateExpandAll,
                                onCheckedChange = { checked ->
                                    vm.updateSettings(settings.copy(reasoningTranslateExpandAll = checked))
                                }
                            )
                        }
                    )
                }
            }
        }
    }
}

/** 图片压缩最大边长允许范围（与设置页文案 512 ~ 8192 对应）。 */
private val IMAGE_MAX_DIMENSION_RANGE = 512..8192

/** 最大边长输入是否合法：必须是 512 ~ 8192 的整数（空串按不合法处理）。 */
private fun isValidMaxDimension(text: String): Boolean =
    text.toIntOrNull()?.let { it in IMAGE_MAX_DIMENSION_RANGE } == true

/**
 * 本页两个卡片组的前导图标位移。
 *
 * 24dp 的图标盒和 16sp 文字的行框虽然等高，但图形在盒子里偏上、又比字身更高，
 * 所以“顶部对齐”时图标头顶会高出文字一截；而两行文字的条目 material3 又把图标
 * 放在整行的中间（也就是两行文字之间），图标会比第一行低一截。两种排法各差一截：
 * - 思维链那几行（描述三行以上）：图标本来就贴着顶部，只需下移，让头顶与第一行文字顶部齐平；
 * - 图片压缩那两行（两行文字）：图标被居中在两行之间，需要上移，回到第一行的位置。
 * 都用 offset 而不是 padding：offset 不参与排版，不影响行高和其它元素。
 */
private val BulbIconOffset = 4.dp
private val ImageIconOffset = (-8).dp

@Composable
private fun HeadlineAlignedIcon(imageVector: ImageVector, offset: Dp) {
    Icon(
        imageVector = imageVector,
        contentDescription = null,
        modifier = Modifier.offset(y = offset),
    )
}
