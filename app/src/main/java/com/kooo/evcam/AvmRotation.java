package com.kooo.evcam;

/**
 * 23 款补盲画面旋转的几何计算。
 *
 * <p>VM 上是 AVMF 帧（1280x800 横版），但补盲窗是 960x540 的横窗。
 * 为了让车侧视野更贴合，右转时把画面右旋 90°，左转时左旋 90°。
 * 窗口尺寸不变，旋转后用等比缩放铺满窗口。
 *
 * <p>本类只做数值计算，不依赖 Android 图形类，便于单元测试。
 */
final class AvmRotation {

    /** 右转：画面右旋 90°。 */
    static final int RIGHT_DEG = 90;
    /** 左转：画面左旋 90°（即 270°）。 */
    static final int LEFT_DEG = -90;

    /**
     * 补盲画面是否旋转 90°。
     *
     * <p>23 款的补盲参考画像是横向的小窗（像车辆侧后视镜视野），
     * 不是竖长条，所以默认不旋转；需要竖版时把这里改成 true。
     */
    static final boolean ROTATE_BLIND_SPOT = false;

    private AvmRotation() {
    }

    /** 按补盲方向返回旋转角：right → 90，left → -90，其它 → 0。 */
    static int forDirection(String cameraPos) {
        if (!ROTATE_BLIND_SPOT) return 0;
        if ("right".equals(cameraPos)) return RIGHT_DEG;
        if ("left".equals(cameraPos)) return LEFT_DEG;
        return 0;
    }

    /** 归一化到 0..359。 */
    static int normalizeDeg(int deg) {
        return ((deg % 360) + 360) % 360;
    }

    /** 旋转后宽高是否互换（90°/270°）。 */
    static boolean isQuarterTurn(int deg) {
        int n = normalizeDeg(deg);
        return n == 90 || n == 270;
    }

    /**
     * 旋转后铺满窗口所需的等比缩放（取较大比例，保证覆盖整个窗口）。
     *
     * <p>窗口尺寸已经按画面比例计算（见 fitWindowSize），这里用 max 保证
     * 像素级完全铺满：即便比例因取整差了千分之一，也只会轻微裁切而不是留黑边。
     */
    static float fillScale(int srcW, int srcH, int viewW, int viewH, int deg) {
        boolean tp = isQuarterTurn(deg);
        int effW = tp ? srcH : srcW;
        int effH = tp ? srcW : srcH;
        return Math.max((float) viewW / effW, (float) viewH / effH);
    }

    /**
     * 旋转后画面完整显示、且不留黑边所需的窗口尺寸（适配屏幕）。
     *
     * <p>23 款画面 1280x800，右转/左转都会旋转 90°，变成 800x1280 的竖图。
     * 横窗口里装竖图必然要么裁掉内容、要么留黑边，所以这里按旋转后的画面比例
     * 重算窗口：高度撑满可用屏幕，宽度按 800/1280 等比，保证完整且无黑边。
     *
     * @return {宽, 高}
     */
    static int[] fitWindowSize(int frameW, int frameH, int deg,
                               int screenW, int screenH) {
        boolean tp = isQuarterTurn(deg);
        int effW = tp ? frameH : frameW;
        int effH = tp ? frameW : frameH;
        if (effW <= 0 || effH <= 0) return new int[]{0, 0};

        // 不旋转时按参考画像做成固定小窗：720×405（16:9），右下角浮起。
        if (!tp) {
            int w = Math.min(BLIND_SPOT_WINDOW_W, Math.max(1, screenW - 20));
            int h = Math.round(w * 9f / 16f);
            if (h > screenH - 20) {
                h = Math.max(1, screenH - 20);
                w = Math.round(h * 16f / 9f);
            }
            return new int[]{w, h};
        }

        // 留出上下边距，避免贴边
        final int margin = 10;
        int maxH = Math.max(1, screenH - margin * 2);
        int maxW = Math.max(1, screenW - margin * 2);

        // 以画面比例为准，先按高度撑满，宽了再按宽度收
        int h = maxH;
        int w = Math.round((float) effW * h / effH);
        if (w > maxW) {
            w = maxW;
            h = Math.round((float) effH * w / effW);
        }
        // 用 cover 缩放时，w/h 必须尽量等于画面比例，否则会有一两个像素的裁切。
        // 这里反过来用宽度校准高度，让两边比例尽量一致。
        if (w > 0 && h > 0) {
            int h2 = Math.round((float) effH * w / effW);
            if (h2 > 0 && h2 <= maxH) h = h2;
        }
        return new int[]{w, h};
    }

    /** 不旋转时补盲小窗的宽度（px）。高度按 16:9 计算。 */
    static final int BLIND_SPOT_WINDOW_W = 720;
}
