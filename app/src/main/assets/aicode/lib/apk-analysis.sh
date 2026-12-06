#!/bin/sh
# APK 静态分析工具（容器侧，不打包进 APK）：
# - Apktool：资源 / smali 解包与回编
# - APKEditor：split APK 合并、资源解码/重建、REF 重构
#
# 工具只在用户选择本场景后下载到 Linux 容器；不复制 Melon 的 on-device DEX、
# PIE 启动器或原生库，避免增大 APK 体积和引入许可证不完整的编译产物。

APKTOOL_VERSION="3.0.3"
APKTOOL_JAR_SHA256="dbf930b076c6b9be08d57c449cacefc3bdd6b71ebd59b3066fc0e1f5b14f9423"
APKEDITOR_VERSION="1.4.9"
APKEDITOR_JAR_SHA256="a9cd40df818845456be6d696de6110c89edf4b0a0580cb83438ed6b25a366e67"
APK_ANALYSIS_DIR="/opt/apk-analysis"

apk_analysis_urls() {
    case "$1" in
        apktool)
            echo "https://github.com/iBotPeaches/Apktool/releases/download/v${APKTOOL_VERSION}/apktool_${APKTOOL_VERSION}.jar"
            echo "https://gh-proxy.com/https://github.com/iBotPeaches/Apktool/releases/download/v${APKTOOL_VERSION}/apktool_${APKTOOL_VERSION}.jar"
            ;;
        apkeditor)
            echo "https://github.com/REAndroid/APKEditor/releases/download/V${APKEDITOR_VERSION}/APKEditor-${APKEDITOR_VERSION}.jar"
            echo "https://gh-proxy.com/https://github.com/REAndroid/APKEditor/releases/download/V${APKEDITOR_VERSION}/APKEditor-${APKEDITOR_VERSION}.jar"
            ;;
    esac
}

apk_analysis_download() {
    dest="$1"
    shift
    mkdir -p "$APK_ANALYSIS_DIR" "$(dirname "$dest")"
    [ -s "$dest" ] && return 0

    tmp="$dest.tmp"
    rm -f "$tmp"
    for url in "$@"; do
        [ -n "$url" ] || continue
        plog "下载 APK 分析工具: $url"
        if command -v curl >/dev/null 2>&1; then
            curl -fsSL --max-time 180 -o "$tmp" "$url" || continue
        elif command -v wget >/dev/null 2>&1; then
            wget -q -T 180 -O "$tmp" "$url" || continue
        else
            plog "缺少 curl/wget，无法下载 $dest"
            rm -f "$tmp"
            return 1
        fi
        if [ -s "$tmp" ]; then
            mv "$tmp" "$dest"
            return 0
        fi
    done
    rm -f "$tmp"
    return 1
}

apk_analysis_verify() {
    expected="$1"
    file="$2"
    actual=$(sha256sum "$file" 2>/dev/null | awk '{print $1}') || actual=""
    if [ "$actual" != "$expected" ]; then
        echo "${C_RED}校验失败：$file${C_RESET}" >&2
        echo "  期望: $expected" >&2
        echo "  实际: ${actual:-无法计算}" >&2
        return 1
    fi
    return 0
}

apk_analysis_write_wrapper() {
    wrapper="$1"
    jar="$2"
    name="$3"
    mkdir -p /usr/local/bin
    cat > "$wrapper" <<EOF
#!/bin/sh
exec java -jar "$jar" "\$@"
EOF
    chmod 0755 "$wrapper"
    plog "已安装 $name 包装脚本: $wrapper"
}

install_apk_analysis_tools() {
    if ! command -v java >/dev/null 2>&1; then
        echo "${C_RED}未安装 Java，Apktool / APKEditor 无法运行。${C_RESET}" >&2
        return 1
    fi

    apktool_jar="$APK_ANALYSIS_DIR/apktool.jar"
    apkeditor_jar="$APK_ANALYSIS_DIR/APKEditor.jar"

    apk_analysis_download "$apktool_jar" $(apk_analysis_urls apktool) || {
        echo "${C_RED}Apktool jar 下载失败。${C_RESET}" >&2
        return 1
    }
    apk_analysis_verify "$APKTOOL_JAR_SHA256" "$apktool_jar" || return 1

    apk_analysis_download "$apkeditor_jar" $(apk_analysis_urls apkeditor) || {
        echo "${C_RED}APKEditor jar 下载失败。${C_RESET}" >&2
        return 1
    }
    apk_analysis_verify "$APKEDITOR_JAR_SHA256" "$apkeditor_jar" || return 1

    apk_analysis_write_wrapper /usr/local/bin/apktool "$apktool_jar" Apktool
    apk_analysis_write_wrapper /usr/local/bin/apk-editor "$apkeditor_jar" APKEditor

    echo "自检 Apktool..."
    java -jar "$apktool_jar" --version >/dev/null || return 1
    echo "自检 APKEditor..."
    java -jar "$apkeditor_jar" -version >/dev/null || return 1

    echo ""
    echo "${C_GREEN}APK 分析工具就绪：${C_RESET}"
    echo "  · apktool：解包 / 回编资源与 smali"
    echo "  · apk-editor：合并 split APK、资源解码/重建、REF 重构"
    echo "  · apksigner / zipalign / aapt2 如需使用，请另选「Kotlin / Android 开发」场景安装 Android SDK。"
    return 0
}
