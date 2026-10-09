## Environment Setup

[English](BUILDING.md) | [简体中文](BUILDING_ZH_CN.md)

### I. Placing the google-services.json File

1. Go to the [Firebase Console](https://console.firebase.google.com/).

2. Create a new project → Add an Android app; you can enter any name for the project.

3. Enter `me.rerere.rikkahub` as the application package name, which should match the `applicationId` in `app/build.gradle.kts`.

> If you plan to build a debug package or have modified the `applicationId`, you should enter the corresponding application package name—for example, `me.rerere.rikkahub.debug` for a debug package.

4. Download `google-services.json` and place it in the `app/` directory.

### II. Basic Environment Setup

1. Basic tools and JDK-17.
```bash
sudo apt update
sudo apt install -y openjdk-17-jdk curl unzip git
```

2. Node.js and pnpm (Node ≥ 22.13, pnpm 11)
```bash
curl -fsSL https://deb.nodesource.com/setup_22.x | sudo -E bash -
sudo apt install nodejs -y
node -v    # Should display v22.x.x
mkdir -p ~/.local/bin
echo 'export PATH="$HOME/.local/bin:$PATH"' >> ~/.bashrc
source ~/.bashrc
npm install -g pnpm@11 --prefix ~/.local
pnpm -v    # Should display 11.x.x
```

### III. Android SDK Configuration

1. Directories and Environment Variables
```bash
mkdir -p ~/Android/Sdk
echo 'export ANDROID_HOME=$HOME/Android/Sdk' >> ~/.bashrc
echo 'export PATH=$ANDROID_HOME/cmdline-tools/latest/bin:$PATH' >> ~/.bashrc
source ~/.bashrc
```

2. Download the Android Command-Line Tools
```bash
cd /tmp
curl -fLO --retry 3 https://dl.google.com/android/repository/commandlinetools-linux-12266719_latest.zip
unzip commandlinetools-linux-*.zip -d $ANDROID_HOME/cmdline-tools/
mv $ANDROID_HOME/cmdline-tools/cmdline-tools $ANDROID_HOME/cmdline-tools/latest
```

3. Install the SDK platform
```bash
yes | sdkmanager --licenses
sdkmanager "platforms;android-37.2"
```

4. The first build downloads things automatically:
   - SDK components (installed by AGP): NDK ~2GB, CMake ~60MB, Build-Tools 36, Platform 37.0, Platform-Tools
   - Gradle itself: distribution ~140MB, JetBrains JDK 21 for the daemon ~500MB
   - Project dependencies: Gradle dependency cache ~2GB, web-ui dependencies ~480MB