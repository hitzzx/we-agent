#!/bin/zsh
# 构建 wechat-echo 菜单栏面板 App。
# 产物：server/dist/weAgentPanel.app（LSUIElement，只有通知栏图标，不占 Dock）
# 用法：zsh server/StatusBarApp/build.sh [--open]
set -euo pipefail

SRC="${0:A:h}"                 # server/StatusBarApp
SERVER="${SRC:h}"              # server
ROOT="${SERVER:h}"             # 仓库根
DIST="$SERVER/dist"
APP="$DIST/weAgentPanel.app"
RES="$APP/Contents/Resources"

echo "==> 源码目录：$SRC"
echo "==> 服务端目录：$SERVER"

echo "==> 清理旧产物"
rm -rf "$APP"
mkdir -p "$APP/Contents/MacOS" "$RES/server" "$RES/defaults"

echo "==> 生成 Info.plist"
cat > "$APP/Contents/Info.plist" <<'PLIST'
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
    <key>CFBundleExecutable</key>
    <string>weAgentPanel</string>
    <key>CFBundleIdentifier</key>
    <string>org.myemo.weagent.panel</string>
    <key>CFBundleName</key>
    <string>weAgent 面板</string>
    <key>CFBundleDisplayName</key>
    <string>wechat-echo 面板</string>
    <key>CFBundlePackageType</key>
    <string>APPL</string>
    <key>CFBundleShortVersionString</key>
    <string>1.0</string>
    <key>CFBundleVersion</key>
    <string>1</string>
    <key>LSMinimumSystemVersion</key>
    <string>13.0</string>
    <key>LSUIElement</key>
    <true/>
    <key>NSHighResolutionCapable</key>
    <true/>
</dict>
</plist>
PLIST

echo "==> 编译 Swift 状态栏应用"
swiftc -O "$SRC/main.swift" -o "$APP/Contents/MacOS/weAgentPanel"

echo "==> 内置一份服务端源码（App 被移到别处时仍可定位）"
cp "$SERVER/app.py" "$RES/server/app.py"
cp "$SERVER/requirements.txt" "$RES/server/requirements.txt"
if [[ -f "$SERVER/.env.example" ]]; then
  cp "$SERVER/.env.example" "$RES/defaults/.env.example"
fi

echo "==> ad-hoc 签名"
xattr -cr "$APP" 2>/dev/null || true
codesign --force --deep --sign - "$APP"
plutil -lint "$APP/Contents/Info.plist"

echo
echo "==> 完成：$APP"
echo "启动：open \"$APP\""
echo "（可选）把面板加入登录项：系统设置 → 通用 → 登录项与扩展 → 添加该 App"

if [[ "${1:-}" == "--open" ]]; then
  open "$APP"
  echo "已启动，点菜单栏的双气泡图标打开主面板"
fi
