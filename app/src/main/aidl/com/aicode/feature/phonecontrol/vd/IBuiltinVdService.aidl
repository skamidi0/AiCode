package com.aicode.feature.phonecontrol.vd;

import android.os.Bundle;
import android.view.Surface;

/**
 * 内置后台虚拟屏 PoC 的特权后端接口。
 *
 * 实现由 Shizuku 以 shell（uid 2000）进程加载；只做系统服务调用和 shell 命令，不持有 App Context。
 */
interface IBuiltinVdService {
    // Shizuku 保留的销毁入口：unbindUserService(remove=true) 时触发，不可改动事务号。
    void destroy() = 16777114;

    Bundle ping() = 1;

    Bundle createDisplay(int width, int height, int dpi, in Surface surface) = 2;

    Bundle releaseDisplay() = 3;

    Bundle launchOnDisplay(int displayId, String componentName) = 4;

    Bundle listDisplays() = 5;
}
