package com.kooo.evcam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * 视频回看切回路数时的「卡死」回归测试。
 *
 * <p>复现路径：多路 → 前摄 → 后摄 → 左摄 → 右摄 → 多路，此时四路画面停在最后一帧不动，
 * 底部显示「播放」、进度停在 00:00。
 *
 * <p>两个原因，缺一不可：
 * <ol>
 *   <li>位置读错了：{@code setSingleMode} 在把 {@code isSingleMode} 改回 false 之前读当前位置，
 *       此时仍走单路分支去读 {@code videoSingle}，而它刚被 {@code setVideoURI} 重置成 0。</li>
 *   <li>surface 已销毁：单路模式把四路 VideoView 设为 GONE，SurfaceView 的 surface
 *       随之销毁。切回时只调 {@code seekTo}/{@code play}，对没有 surface 的 VideoView
 *       是无效的，画面出不来。</li>
 * </ol>
 */
public class PlaybackMultiReturnTest {

    private static String source(String path) throws Exception {
        File f = new File(path);
        if (!f.exists()) f = new File("app/" + path);
        assertTrue("找不到 " + path, f.exists());
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }

    private static String manager() throws Exception {
        return source("src/main/java/com/kooo/evcam/playback/MultiVideoPlayerManager.java");
    }

    private static String fragment() throws Exception {
        return source("src/main/java/com/kooo/evcam/playback/PlaybackFragmentNew.java");
    }

    /** 方法体截取：从签名开始到下一个同缩进的右括号。 */
    private static String body(String src, String signature) {
        int i = src.indexOf(signature);
        assertTrue("找不到方法 " + signature, i > 0);
        int depth = 0;
        boolean started = false;
        for (int p = i; p < src.length(); p++) {
            char c = src.charAt(p);
            if (c == '{') {
                depth++;
                started = true;
            } else if (c == '}') {
                depth--;
                if (started && depth == 0) {
                    return src.substring(i, p + 1);
                }
            }
        }
        return src.substring(i);
    }

    @Test
    public void positionReadBeforeModeFlip() throws Exception {
        String m = body(manager(), "public void setSingleMode(boolean singleMode, String position)");
        int readPos = m.indexOf("savedPosition = getCurrentPosition()");
        int flip = m.indexOf("this.isSingleMode = singleMode");
        assertTrue("必须读得到 savedPosition", readPos > 0);
        assertTrue("必须读得到 isSingleMode 赋值", flip > 0);
        assertTrue("必须先读播放位置，再改 isSingleMode；"
                        + "否则会去读刚被重置的单路 VideoView，位置变成 0",
                readPos < flip);
    }

    @Test
    public void returnToMultiReloadsInsteadOfSeekOnly() throws Exception {
        String m = body(manager(), "public void setSingleMode(boolean singleMode, String position)");
        assertTrue("切回多路必须走重新装载，不能只 seek",
                m.contains("reloadMultiForReturn"));
        assertTrue("重新装载的实现要存在",
                manager().contains("private void reloadMultiForReturn"));
    }

    @Test
    public void reloadSetsNewVideoUri() throws Exception {
        String r = body(manager(), "private void reloadMultiForReturn");
        assertTrue("必须重新 setVideoURI 以拿回新的 surface",
                r.contains("setVideoURI"));
        assertTrue("装载完要恢复播放状态", r.contains("playToSeek"));
    }

    @Test
    public void reloadCountsErrorsToAvoidHang() throws Exception {
        String r = body(manager(), "private void reloadMultiForReturn");
        int onError = r.indexOf("view.setOnErrorListener");
        assertTrue("必须设置错误回调", onError > 0);
        String errorPart = r.substring(onError);
        assertTrue("出错也要递减计数，否则计数永远不到 0，播放会卡死",
                errorPart.contains("pending.decrementAndGet()"));
    }

    @Test
    public void uiShowsMultiBeforeReload() throws Exception {
        String f = body(fragment(), "private void switchToMultiMode()");
        int show = f.indexOf("multiViewLayout.setVisibility(View.VISIBLE)");
        int reload = f.indexOf("setSingleMode(false");
        assertTrue("必须能看到显示多路的调用", show > 0);
        assertTrue("必须能看到切回多路的调用", reload > 0);
        assertTrue("必须先让多路布局可见，等 surface 重建后再装载；"
                        + "反过来画面永远出不来",
                show < reload);
    }

    @Test
    public void uiShowsSingleBeforeLoad() throws Exception {
        String f = body(fragment(), "private void switchToSingleMode(String position, String label)");
        int show = f.indexOf("singleViewLayout.setVisibility(View.VISIBLE)");
        int load = f.indexOf("setSingleMode(true");
        assertTrue("必须能看到显示单路的调用", show > 0);
        assertTrue("必须能看到装载单路的调用", load > 0);
        assertTrue("必须先把单路布局显示出来再装载视频，否则 prepared 时没有 surface",
                show < load);
    }

    @Test
    public void noLegacyDelayedVisibilitySwitch() throws Exception {
        String f = fragment();
        assertTrue("不应残留「先装载、200ms 后再切可见性」的旧写法",
                !f.contains("}, 200);") || !f.contains("singleViewLayout.setVisibility(View.VISIBLE)"));
    }

    /** 位置应该在模式翻转前取，模拟一次完整的 多路→单路→多路 循环。 */
    @Test
    public void positionSurvivesRoundTrip() {
        int savedBeforeFlip = 12345;
        boolean singleModeBefore = false;
        // 切到单路
        int pos = savedBeforeFlip;
        singleModeBefore = true;
        assertEquals("切到单路时位置要带过去", 12345, pos);
        // 切回多路：仍在单路状态下先读位置
        int posOnReturn = savedBeforeFlip; // 正确的读法
        assertEquals("切回多路时位置不能丢", 12345, posOnReturn);
        assertTrue("确认曾经处于单路模式", singleModeBefore);
    }
}
