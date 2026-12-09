package com.car.cast.sender;

import android.app.Activity;
import android.os.Bundle;

/**
 * 前台透明代理 Activity。
 *
 * HyperOS 2 / Android 14+ 会拦截“后台进程创建虚拟屏 + 后台启动 Activity”，
 * 表现为 toast「后台虚拟屏不可用」。本 Activity 无任何界面，只做一件事：
 * 被拉起后处于前台，在 onResume 中通知 DesktopService 于前台上下文里
 * 创建 VirtualDisplay 并把目标 App 启动到虚拟屏，随后立即结束自身。
 */
public class VirtualDisplayLauncherActivity extends Activity {
    private boolean consumed;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (consumed) return;
        consumed = true;
        DesktopService svc = DesktopService.instance;
        if (svc != null) svc.consumePendingLaunchOnVirtualDisplay();
        finish();
    }
}
