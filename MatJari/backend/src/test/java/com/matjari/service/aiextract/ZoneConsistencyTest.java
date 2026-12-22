package com.matjari.service.aiextract;

import org.junit.jupiter.api.Test;

import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ZoneConsistencyTest {

    @Test
    void findsLegendChipsBelowMapButNotTextGlyphs() {
        BufferedImage img = new BufferedImage(600, 500, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, 600, 500);
        Color[] colors = {new Color(70, 185, 200), new Color(30, 40, 90), new Color(230, 100, 140)};
        List<ShapeSegmenter.Segment> blocks = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            g.setColor(colors[i]);
            g.fillRect(50 + i * 180, 50, 140, 250);
            blocks.add(new ShapeSegmenter.Segment(i + 1, List.of(new int[]{50 + i * 180, 50}, new int[]{190 + i * 180, 50},
                    new int[]{190 + i * 180, 300}, new int[]{50 + i * 180, 300}), 140 * 250, 120 + i * 180, 175, 0.5, 150));
        }
        // 범례: 원형 칩 + 굵은 글자(글자 획은 칩으로 잡히면 안 된다)
        g.setFont(new Font(Font.SERIF, Font.BOLD, 18));
        for (int i = 0; i < 3; i++) {
            g.setColor(colors[i]);
            g.fillOval(60 + i * 180, 400, 14, 14);
            g.setColor(new Color(40, 40, 60));
            g.drawString("Seat Rae", 80 + i * 180, 414);
        }
        g.dispose();
        List<ZoneConsistency.Chip> chips = ZoneConsistency.legendChips(img, blocks);
        assertThat(chips).hasSize(3);
        for (int i = 0; i < 3; i++) {
            assertThat(ZoneConsistency.dist(chips.get(i).rgb(), colors[i].getRGB())).isLessThan(ZoneConsistency.SAME_COLOR);
        }
    }

    @Test
    void lightLegendDoesNotAcceptGrayStructure() {
        // 화정체육관: 배경 연회색에 흰색·연두·보라 칩. 범례에 없는 짙은 회색 단(연두와 RGB 거리 36)은 범례 색이 아니다
        List<ZoneConsistency.Chip> chips = List.of(new ZoneConsistency.Chip(0, 0, 9, 9, 0xFFF3F5F2),
                new ZoneConsistency.Chip(20, 0, 29, 9, 0xFFA6B1A0), new ZoneConsistency.Chip(40, 0, 49, 9, 0xFFB399C0));
        int bg = 0xFFC6CEC3;
        assertThat(ZoneConsistency.inLegend(0xFFA4B2A1, chips, bg)).isTrue();
        assertThat(ZoneConsistency.inLegend(0xFF949494, chips, bg)).isFalse();
        // 어두운 배경에서는 허용 폭이 그대로(50)다
        assertThat(ZoneConsistency.tolerance(chips.get(1), chips, 0xFF050505, ZoneConsistency.SAME_COLOR)).isEqualTo(ZoneConsistency.SAME_COLOR);
    }

    @Test
    void textBreakIsEndToEndButFrontStripRunsAlongside() {
        // 가는 블록이 글자로 끊긴 두 조각은 끝과 끝이 마주 본다(잇는다)
        assertThat(ZoneConsistency.sideStrip(new int[]{100, 100, 160, 110}, new int[]{172, 100, 240, 110})).isFalse();
        // 블록 긴 변 옆에 나란히 선 앞쪽 띠(화정체육관)는 따로 둔다
        assertThat(ZoneConsistency.sideStrip(new int[]{100, 100, 200, 112}, new int[]{100, 116, 200, 220})).isTrue();
        // 글자 테두리의 섞인 색(흰 글자 + 보라 블록)은 두 색을 잇는 선 위에 있다
        assertThat(ZoneConsistency.blendDist(0xFFE090FC, 0xFFC528FB, 0xFFFEC8FE)).isLessThan(30);
        assertThat(ZoneConsistency.blendDist(0xFF181818, 0xFFC528FB, 0xFFFEC8FE)).isGreaterThan(100);
    }

    @Test
    void tileRereadThatDropsADigitIsDetected() {
        // 확대 타일이 두 자리 번호의 '1'을 빠뜨린 경우(213836 T11 → T1)
        assertThat(DetailExtractionService.droppedOne("T11", "T1")).isTrue();
        assertThat(DetailExtractionService.droppedOne("T13", "T3")).isTrue();
        assertThat(DetailExtractionService.droppedOne("213", "23")).isTrue();
        assertThat(DetailExtractionService.droppedOne("T11", "T12")).isFalse();
        assertThat(DetailExtractionService.droppedOne("AB", "A")).isFalse();
    }

    @Test
    void seriesKeySplitsHundredsAndPrefixes() {
        assertThat(ZoneConsistency.seriesKey("311")).isEqualTo(ZoneConsistency.seriesKey("322"));
        assertThat(ZoneConsistency.seriesKey("311")).isNotEqualTo(ZoneConsistency.seriesKey("411"));
        assertThat(ZoneConsistency.seriesKey("T01")).isEqualTo(ZoneConsistency.seriesKey("T17"));
        assertThat(ZoneConsistency.seriesKey("STANDING R")).isNull();
    }

    @Test
    void eraseTextPaintsWhiteDigitsWithBlockColor() {
        int w = 60, h = 40, blue = 0xFF5B9FFF, white = 0xFFFFFFFF, black = 0xFF050505;
        int[] px = new int[w * h];
        java.util.Arrays.fill(px, black);
        for (int y = 5; y < 35; y++) {
            for (int x = 5; x < 55; x++) {
                px[y * w + x] = blue;
            }
        }
        for (int y = 12; y < 28; y++) { // 폭 2px 세로 획 두 개(숫자 '11')
            px[y * w + 25] = white;
            px[y * w + 26] = white;
            px[y * w + 33] = white;
            px[y * w + 34] = white;
        }
        int[] out = ShapeSegmenter.eraseText(px, new int[]{5, 5, 5}, w, h);
        assertThat(out[20 * w + 25]).isEqualTo(blue);
        assertThat(out[20 * w + 34]).isEqualTo(blue);
        assertThat(out[2 * w + 2]).isEqualTo(black);
    }

    private static ShapeSegmenter.Segment block(int id, int x, int y, int w, int h, double sat, double val) {
        return new ShapeSegmenter.Segment(id, List.of(new int[]{x, y}, new int[]{x + w, y}, new int[]{x + w, y + h}, new int[]{x, y + h}),
                w * h, x + w / 2, y + h / 2, sat, val);
    }

    @Test
    void sameColoredTextPiecesAreNotALegend() {
        // 멜론 214353(태연): 안내문의 연한 글자 조각 3개(거의 같은 색)를 범례로 봐 흰 구역을 모두 뺐다
        assertThat(ZoneConsistency.distinctColors(List.of(new ZoneConsistency.Chip(0, 0, 9, 9, 0xFFC9E8F4),
                new ZoneConsistency.Chip(20, 0, 29, 9, 0xFFCCE9F3), new ZoneConsistency.Chip(40, 0, 49, 9, 0xFFC6EBF3)))).isFalse();
        assertThat(ZoneConsistency.distinctColors(List.of(new ZoneConsistency.Chip(0, 0, 9, 9, 0xFFFFFFFF),
                new ZoneConsistency.Chip(20, 0, 29, 9, 0xFFCDF49D)))).isTrue();
    }

    @Test
    void legendThatRejectsMostConfirmedZonesIsIgnored() {
        java.util.Map<String, List<Integer>> zones = new java.util.LinkedHashMap<>();
        java.util.Map<Integer, ShapeSegmenter.Segment> byId = new java.util.HashMap<>();
        java.util.Map<Integer, Integer> color = new java.util.HashMap<>();
        java.util.Map<Integer, String> reread = new java.util.HashMap<>();
        for (int i = 1; i <= 6; i++) {
            zones.put(String.valueOf(i), List.of(i));
            byId.put(i, block(i, i * 50, 0, 40, 40, 0, 255));
            color.put(i, 0xFFFFFFFF);
            reread.put(i, String.valueOf(i));
        }
        int bg = 0xFF6EAFC8;
        List<ZoneConsistency.Chip> wrong = List.of(new ZoneConsistency.Chip(0, 0, 9, 9, 0xFFE0E080), new ZoneConsistency.Chip(20, 0, 29, 9, 0xFF8DDADD));
        List<ZoneConsistency.Chip> right = List.of(new ZoneConsistency.Chip(0, 0, 9, 9, 0xFFFFFFFF), new ZoneConsistency.Chip(20, 0, 29, 9, 0xFF8DDADD));
        assertThat(ZoneConsistency.legendMismatch(zones, byId, color, wrong, bg, reread)).isTrue();
        assertThat(ZoneConsistency.legendMismatch(zones, byId, color, right, bg, reread)).isFalse();
        // 이름이 다시 읽히지 않은 구역은 근거가 없어 기존 규칙(범례 밖 색 제외)을 그대로 쓴다
        assertThat(ZoneConsistency.legendMismatch(zones, byId, color, wrong, bg, java.util.Map.of())).isFalse();
    }

    @Test
    void bigWhiteFloorBlockStaysWhenSeatsAreWhiteButGrayStructureIsDropped() {
        List<ShapeSegmenter.Segment> found = new ArrayList<>();
        for (int i = 1; i <= 8; i++) {
            found.add(block(i, i * 60, 200, 50, 50, 0, 255));
        }
        found.add(block(9, 100, 0, 90, 80, 0, 255)); // 흰 플로어(A·B·D)
        found.add(block(10, 300, 0, 90, 80, 0.05, 150)); // 회색 구조물
        assertThat(ShapeSegmenter.dropStageLike(found)).extracting(ShapeSegmenter.Segment::id).contains(9).doesNotContain(10);
    }

    @Test
    void resultWithNamesButNoShapesIsNotReusable() {
        var named = new DetailExtractionService.ZoneDto("41", null);
        var shaped = new DetailExtractionService.ZoneDto("42", List.of(List.of(List.of(0, 0), List.of(10, 0), List.of(10, 10))));
        assertThat(DetailExtractionService.mapMissing(response(List.of(named)))).isTrue();
        assertThat(DetailExtractionService.mapMissing(response(List.of(named, shaped)))).isFalse();
        assertThat(DetailExtractionService.mapMissing(response(List.of()))).isFalse(); // 회차만 읽은 결과는 그대로 보관한다
    }

    private static DetailExtractionService.Response response(List<DetailExtractionService.ZoneDto> zones) {
        return new DetailExtractionService.Response(List.of(), "NONE", zones, null, true, false, false, false);
    }
}
