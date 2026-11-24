package com.kooo.evcam;

/**
 * 远程查看功能总开关。
 *
 * 目前钉钉/Telegram/飞书/心跳推图暂时下线：
 * - 菜单入口已移除；
 * - 自动启动、Service 启动、心跳推图初始化都会被这里拦住；
 * - 代码文件保留，后续把 ENABLED 改回 true 即可恢复。
 */
public final class RemoteFeatures {
    public static final boolean ENABLED = false;

    private RemoteFeatures() {
    }
}
