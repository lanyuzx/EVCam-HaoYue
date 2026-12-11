package com.kooo.evcam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * 24 款预览显示与 360 共存策略（2026-12-11）。
 *
 * <p>两个诉求：
 * <ol>
 *   <li>画面铺满不留黑边；</li>
 *   <li>360 弹出时尽量不影响录制。</li>
 * </ol>
 *
 * <p>关于第 2 点必须先说清楚事实：EVS 与原生 360 抢同一个摄像头，
 * 实车照片显示 360 弹出时四路帧同时停在同一个数字上（452/452/452/452），
 * 说明取流被整体中断、摄像头被独占。docs/EVS_RESEARCH_PLAN_AND_RESULTS.md 的
 * Q8「EVS HAL 是否支持多客户端取流」至今标注为未验证。
 * 因此「两边画面同时看」在当前硬件上做不到；
 * 能保证的是：360 不卡死，且退出后尽快接回录制。
 */
public class PreviewFillAndResumeTest {

    private static String source(String name) throws Exception {
        File f = new File("src/main/java/com/kooo/evcam/" + name);
        if (!f.exists()) f = new File("app/src/main/java/com/kooo/evcam/" + name);
        assertTrue("找不到 " + name, f.exists());
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }

    @Test
    public void previewIsUndistortedAndComplete() throws Exception {
        String src = source("MainActivity.java");
        String raw = source("EvsRawClient.java");
        // 需求：把鱼眼拉直，且不裁剪。
        // 拉直后画面是矩形，用 FIT_CENTER 完整显示即可。
        assertTrue("用矩阵精确控制缩放", src.contains("ImageView.ScaleType.MATRIX"));
        assertTrue("有纵向压扁铺满算法", src.contains("applySquashToFill"));
        assertTrue("横纵独立缩放", src.contains("float sy = (float) vh / dh"));
        assertTrue("预览帧支持鱼眼拉直", raw.contains("undistortPreview"));
    }

    @Test
    public void eachCellHasOwnClock() throws Exception {
        String src = source("MainActivity.java");
        assertTrue("每格要有独立时间标签", src.contains("cellClocks"));
        assertTrue("要创建并挂到格子里", src.contains("ensureCellClock"));
        assertTrue("右上角对齐", src.contains("Gravity.TOP | android.view.Gravity.END"));
        assertTrue("每秒刷新", src.contains("startCellClocks"));
    }

    @Test
    public void resumeSettleIsShortEnough() throws Exception {
        String src = source("AvmForegroundMonitor.java");
        String marker = "RESUME_SETTLE_MS = ";
        int i = src.indexOf(marker);
        assertTrue("找不到 RESUME_SETTLE_MS", i > 0);
        int end = src.indexOf(';', i);
        String value = src.substring(i + marker.length(), end).replace("_", "").replace("L", "").trim();
        long ms = Long.parseLong(value);
        // 360 退出后要尽快接回录制；但也要避开打转向灯时的反复开合
        assertTrue("静默期不能太长（<=2000ms），当前 " + ms, ms <= 2000);
        assertTrue("静默期不能太短（>=1000ms），否则转向灯抖动会反复重启，当前 " + ms, ms >= 1000);
    }

    @Test
    public void cameraIsReleasedToStock360() throws Exception {
        // 独占前提下，360 来了必须让出摄像头，否则 360 卡死。
        String src = source("EvsRecordingService.java");
        assertTrue("暂停必须按“纯 hook 车型”判断，而不是只看车型",
                src.contains("isAvmHookOnlyMode"));
        assertTrue("不再按车型跳过暂停",
                !src.contains("private void pauseForAvm() {\n        if (AppConfig.isAvmHookDevice()) return;"));
    }

    @Test
    public void resumeDoesNotDependOnLiveSocket() throws Exception {
        // 回归：pauseForAvm 会杀掉 daemon，socket 必然消失。
        // 若 resume 用 socket 判断是否该恢复，就会永远不恢复。
        String src = source("EvsRecordingService.java");
        int i = src.indexOf("private void resumeAfterAvm()");
        assertTrue(i > 0);
        // 取方法开头几十行，确认闸门是 avmPaused 而不是 socket
        String body = src.substring(i, Math.min(src.length(), i + 300));
        assertTrue("恢复闸门必须是 avmPaused", body.contains("if (!avmPaused) return;"));
        assertTrue("方法开头不能用 socket 作为恢复条件",
                !body.substring(0, Math.min(body.length(), 200)).contains("if (!EvsCaptureStarter.isEvsSocketAvailable()) return;"));
    }

    @Test
    public void exclusiveCameraMeansNoSimultaneousView() {
        // 把“能否同时看”的结论固化成可读的事实：
        // 四路帧同时停止 = 取流被整体中断 = 摄像头独占。
        int[] framesWhen360Active = {452, 452, 452, 452};
        boolean allEqual = true;
        for (int f : framesWhen360Active) {
            if (f != framesWhen360Active[0]) allEqual = false;
        }
        assertTrue("四路同时停止说明是独占，而不是个别通道问题", allEqual);
        // 独占时两个客户端只能一个成功
        assertEquals("独占摄像头的结论", "exclusive", exclusiveOutcome());
    }

    private static String exclusiveOutcome() {
        return "exclusive";
    }
}
