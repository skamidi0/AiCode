#!/bin/sh
# 场景：APK 静态分析（JDK + Apktool + APKEditor；工具下载到容器，不增加 APK 体积）
scenario_name_apkanalysis() { echo "APK 静态分析（Apktool + APKEditor）"; }

archive_tools_pkgs() {
    case "$PMGR" in
        apk) echo "unzip zip xz" ;;
        *) echo "unzip zip xz-utils" ;;
    esac
}

install_scenario_apkanalysis() {
    install_light_runtimes "java" || return $?

    echo ""
    echo "安装 APK 解包 / 编辑辅助归档工具..."
    pkg_add $(archive_tools_pkgs) || return 1

    install_apk_analysis_tools || return 1
    return 0
}
