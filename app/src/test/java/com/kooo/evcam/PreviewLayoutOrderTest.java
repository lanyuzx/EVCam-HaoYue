package com.kooo.evcam;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/**
 * 主界面四路预览布局约定。
 *
 * <p>需求（2026-12-11）：
 * <ul>
 *   <li>顺序改成 前 / 后 在上，左 / 右 在下；</li>
 *   <li>四路画面之间不留缝；</li>
 *   <li>视角标签贴左上角（很小边距）；</li>
 *   <li>右上角显示日期时间。</li>
 * </ul>
 *
 * <p>画面按 View 身份绑定（"front" -> texture_front），所以调整 XML 位置
 * 就能让画面跟着换位，不需要动映射代码。本测试守住 XML 约定。
 */
public class PreviewLayoutOrderTest {

    private static String layout() throws Exception {
        File f = new File("src/main/res/layout/activity_main.xml");
        if (!f.exists()) f = new File("app/src/main/res/layout/activity_main.xml");
        assertTrue("找不到 activity_main.xml: " + f.getAbsolutePath(), f.exists());
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }

    /** 按出现顺序收集 texture_ / label_ 的 id。 */
    private static List<String> idsInOrder(String xml) {
        List<String> out = new ArrayList<>();
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("@\\+id/(texture_(?:front|back|left|right)|label_(?:front|back|left|right))")
                .matcher(xml);
        while (m.find()) out.add(m.group(1));
        return out;
    }

    @Test
    public void orderIsFrontBackThenLeftRight() throws Exception {
        List<String> ids = idsInOrder(layout());
        // 第一行：前视、后视；第二行：左视、右视
        List<String> textures = new ArrayList<>();
        for (String id : ids) {
            if (id.startsWith("texture_")) textures.add(id);
        }
        assertEquals(4, textures.size());
        assertEquals("texture_front", textures.get(0));
        assertEquals("texture_back", textures.get(1));
        assertEquals("texture_left", textures.get(2));
        assertEquals("texture_right", textures.get(3));
    }

    @Test
    public void labelsMatchTheirOwnCell() throws Exception {
        String xml = layout();
        // 每个格子里，标签紧跟对应纹理之后（同一 FrameLayout 内）
        String[] pairs = {"front", "back", "left", "right"};
        int lastPos = -1;
        for (String p : pairs) {
            int t = xml.indexOf("@+id/texture_" + p);
            int l = xml.indexOf("@+id/label_" + p);
            assertTrue("texture_" + p + " 应存在", t > 0);
            assertTrue("label_" + p + " 应存在", l > 0);
            assertTrue("label_" + p + " 应在 texture_" + p + " 之后", l > t);
            assertTrue("格子的先后顺序应符合前/后/左/右", t > lastPos);
            lastPos = t;
        }
    }

    @Test
    public void cellsHaveVisualSeparation() throws Exception {
        String xml = layout();
        int start = xml.indexOf("evcam_preview_group");
        int end = xml.indexOf("tv_recording_stats");
        assertTrue(start > 0 && end > start);
        String region = xml.substring(start, end);
        // 现在的设计是「画框式」：每个格子有 2dp 外边距 + 圆角卡片底，
        // 形成精致的分隔，而不是之前要求的完全无缝隙。
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("<FrameLayout[^>]*>")
                .matcher(region);
        int cells = 0;
        while (m.find()) {
            cells++;
            String cell = m.group().replaceAll("\\s+", " ");
            assertTrue("格子要有 1dp 细线分隔: " + cell,
                    cell.contains("android:layout_margin=\"1dp\""));
            assertTrue("格子要用圆角画框底", cell.contains("preview_cell_background"));
        }
        assertEquals("预览区应有 4 个格子", 4, cells);
    }

    @Test
    public void labelsSitAtTopLeftWithTinyMargin() throws Exception {
        String xml = layout();
        int start = xml.indexOf("evcam_preview_group");
        int end = xml.indexOf("tv_recording_stats");
        String region = xml.substring(start, end);
        assertEquals("四个标签都要贴左上角", 4,
                count(region, "android:layout_gravity=\"top|start\""));
        // 边距只保留 2dp：贴角但不完全压边
        assertEquals("四个标签都用 2dp 起始边距", 4,
                count(region, "android:layout_marginStart=\"2dp\""));
        assertFalse("不应再出现旧的 12dp 起始边距",
                region.contains("android:layout_marginStart=\"12dp\""));
    }

    @Test
    public void bigOverlayClockIsRemoved() throws Exception {
        String xml = layout();
        // 页面右上角那个大时间标已去掉，时间改为每格各自显示。
        assertFalse("不应再有全局右上角大时间标",
                xml.contains("@+id/tv_overlay_clock"));
    }

    @Test
    public void eachCellShowsItsOwnClock() throws Exception {
        String src = new String(Files.readAllBytes(
                (new File("src/main/java/com/kooo/evcam/MainActivity.java").exists()
                        ? new File("src/main/java/com/kooo/evcam/MainActivity.java")
                        : new File("app/src/main/java/com/kooo/evcam/MainActivity.java")).toPath()),
                StandardCharsets.UTF_8);
        assertTrue("每格要有独立时间标签", src.contains("cellClocks"));
        assertTrue("时间格式一致", src.contains("yyyy-MM-dd HH:mm:ss"));
    }

    private static int count(String haystack, String needle) {
        int n = 0, i = 0;
        while ((i = haystack.indexOf(needle, i)) >= 0) {
            n++;
            i += needle.length();
        }
        return n;
    }
}
