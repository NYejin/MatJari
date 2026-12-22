package com.matjari.service.aiextract;

import org.springframework.stereotype.Component;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.MemoryCacheImageOutputStream;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.Polygon;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/**
 * 좌석표 이미지에서 색이 같은 덩어리(구역 도형 후보)를 고전적인 영상 처리로 찾는다(AI 좌표 대신 실제 픽셀 윤곽을 쓰기 위함).
 * 순서: 테두리 중앙값을 배경색으로 보고 배경과 다른 픽셀만 남김 -> 색을 24단계로 묶어 같은 색끼리 -> 5x5 닫기(작은 틈 메움) ->
 * 연결 요소 -> 외곽선 따라가기 -> 꼭짓점 줄이기(RDP) -> 큰 도형 안에 든 작은 도형(글자 등) 제거.
 * 글꼴에 의존하지 않도록 번호는 자체 5x7 숫자 모양으로 그린다(서버에 폰트가 없어도 동작).
 */
@Component
public class ShapeSegmenter {

    static final int MAX_SEGMENTS = 200; // 돔 경기장은 구역이 100개 가까이에 조각·잡티까지 있어 150개로는 모자라다
    private static final int BG_DISTANCE = 38;
    private static final int FAINT_DISTANCE = 16;
    /** 같은 블록 색으로 묶는 대표색과의 거리(RGB). JPEG 번짐·안티앨리어싱으로 흔들리는 폭보다 크고, 이웃한 다른 등급 색(빨강/주황 등) 차이보다 작다. */
    private static final int PALETTE_DIST = 34;
    /** 색 무관 덩어리 찾기에서 배경으로 보지 않는 최소 거리들(블록 사이 어두운 틈의 번진 색을 배경 쪽으로 보낸다). 차례로 돌며 겹치지 않는 블록만 보탠다. */
    private static final int[] ANY_DISTANCES = {60, 100};
    private static final int MIN_KEY_PIXELS = 150;
    private static final int MIN_AREA = 300;
    private static final int MAX_VERTICES = 40;
    /** 가로·세로 중 짧은 변이 이보다 작으면(글자 조각·가는 선) 구역 도형 후보에서 뺀다. */
    private static final int MIN_SIDE = 16;
    /** 작은 블록 예외(숫자가 큰 소형 블록·얇은 띠): 픽셀 수와 짧은 변의 하한. */
    private static final int SMALL_AREA = 120;
    private static final int SMALL_SIDE = 10;
    /** 이미지의 이 비율을 넘는 덩어리는 배경 그라데이션 등으로 보고 도형 후보에서 뺀다(무대도 이보다 작다). */
    private static final double MAX_AREA_RATIO = 0.10;
    /** 이 크기(픽셀) 이하의 닫힌 구멍은 글자 자리로 보고 메운다. */
    private static final int MAX_HOLE = 500;
    /** 색 묶음의 연결 요소가 이보다 작으면 잡티로 보고 버린다(합치기 전 기준이라 작다). */
    private static final int MIN_COMPONENT = 120;
    /** 서로 다른 색 요소를 한 도형으로 합치는 조건: 맞닿은 점 수 / 두 요소의 최소 평균 채도. */
    private static final int MERGE_CONTACT = 10;
    private static final double MERGE_SAT = 0.30;
    /** 맞닿은 점 수가 작은 쪽 요소 크기의 이 비율 이상이어야 합친다(한 블록 안의 두 색은 길게 맞닿고, 간격이 좁은 이웃 블록은 짧게 닿는다). */
    private static final double MERGE_RATIO = 0.2;
    /** 합칠 때 두 요소 모두 이 크기(픽셀) 이상이어야 한다: 작은 경계 조각이 서로 다른 블록을 잇는 다리가 되는 것을 막는다. */
    private static final int MERGE_MIN_AREA = 250;
    /** 합칠 수 있는 요소의 최대 크기(이미지 대비 비율). 블록 한 개는 1% 안팎이다. */
    private static final double MERGE_MAX_RAW_RATIO = 0.04;

    /** pixels: 외곽 꼭짓점 [x,y] 목록(원본 픽셀 좌표). */
    public record Segment(int id, List<int[]> pixels, int area, int cx, int cy, double sat, double val) {}

    public record Result(int width, int height, List<Segment> segments, byte[] annotatedJpeg, byte[] tilesJpeg) {}

    public Result segment(byte[] jpeg) {
        return segment(jpeg, false);
    }

    /** 무채색으로 볼 채도 상한. */
    private static final double GRAY_SAT = 0.15;

    /**
     * dropGray: 좌석 등급 범례에 회색이 없는 지도에서 회색(무채색) 픽셀을 배경으로 칠한 뒤 나눈다. 회색 부분은 좌석이 아니라 구조물·판매하지 않는
     * 자리이므로, 회색과 분홍이 한 블록으로 합쳐지던 조각(화정체육관 I·F 블록과 옆 띠)이 분홍 부분만 남는다(사용자 지시 2026-10-20).
     */
    public Result segment(byte[] jpeg, boolean dropGray) {
        BufferedImage img;
        try {
            img = ImageIO.read(new ByteArrayInputStream(jpeg));
        } catch (IOException e) {
            return null;
        }
        if (img == null) {
            return null;
        }
        int w = img.getWidth(), h = img.getHeight();
        if (w < 50 || h < 50 || (long) w * h > 12_000_000L) {
            return null;
        }
        int[] raw = img.getRGB(0, 0, w, h, null, 0, w);
        int[] rgb = medianFilter(raw, w, h); // 빗금·디더링 질감을 지워 같은 블록이 한 색이 되게 한다
        int[] bg = dominantColor(rgb, w, h);
        if (dropGray) {
            int bgRgb = 0xFF000000 | (bg[0] << 16) | (bg[1] << 8) | bg[2];
            for (int i = 0; i < rgb.length; i++) {
                if (grayish(rgb[i])) {
                    rgb[i] = bgRgb;
                }
                if (grayish(raw[i])) {
                    raw[i] = bgRgb;
                }
            }
        }
        List<Segment> found = pass(rgb, raw, bg, w, h, BG_DISTANCE);
        found.addAll(faintExtras(found, pass(rgb, raw, bg, w, h, FAINT_DISTANCE), 0.5));
        for (int dist : ANY_DISTANCES) { // 빛 번짐이 있는 지도(NCT 고척돔)는 번진 테두리가 블록을 이어서 더 높은 문턱에서만 블록이 갈라진다
            found.addAll(blockExtras(found, solidInside(anyColorPass(raw, bg, w, h, dist), found)));
        }
        // 블록을 거의 덮는 흰 번호 때문에 아예 못 찾은 블록(고척돔 311·312): 번호를 둘레 블록 색으로 지운 이미지로 한 번 더 나눠, 이미 찾은 도형과
        // 겹치지 않는 블록 크기 도형만 보탠다(더하기만 하므로 이미 잘 찾은 지도는 그대로다). AI 에 보내는 이미지는 원본 그대로다
        found.addAll(insideBlocks(found, blockExtras(found, pass(eraseText(rgb, bg, w, h), raw, bg, w, h, BG_DISTANCE))));
        // 큰 것부터 남기고, 더 큰 도형 안에 중심이 든 작은 도형(글자 조각 등)은 버린다
        found.sort(Comparator.comparingInt(Segment::area).reversed());
        List<Segment> kept = new ArrayList<>();
        List<Polygon> keptPolys = new ArrayList<>();
        for (Segment s : found) {
            boolean inside = false;
            for (int k = 0; k < kept.size(); k++) {
                // 블록 안의 글자 조각(블록이 2~10배 큼)만 버린다. 거대한 배경 덩어리는 그 안의 블록을 지우면 안 된다
                // 외곽선이 헐렁한(휜 띠) 도형은 감싼 영역 안에 다른 블록이 있으므로 글자 조각 판정에 쓰지 않는다
                if (kept.get(k).area() >= s.area() * 2 && kept.get(k).area() <= s.area() * 10 && !loose(kept.get(k)) && keptPolys.get(k).contains(s.cx(), s.cy())) {
                    inside = true;
                    break;
                }
            }
            if (!inside && kept.size() < MAX_SEGMENTS) {
                kept.add(s);
                keptPolys.add(toPolygon(s.pixels()));
            }
        }
        // 위→아래·왼→오른쪽 순으로 번호를 매긴다(번호가 읽기 순서와 비슷해 AI가 찾기 쉽다)
        kept.sort(Comparator.comparingInt((Segment s) -> s.cy() / 40).thenComparingInt(Segment::cx));
        List<Segment> numbered = new ArrayList<>();
        for (int i = 0; i < kept.size(); i++) {
            Segment s = kept.get(i);
            numbered.add(new Segment(i + 1, s.pixels(), s.area(), s.cx(), s.cy(), s.sat(), s.val()));
        }
        return new Result(w, h, List.copyOf(numbered), annotate(img, numbered), tileSheet(img, numbered));
    }

    /**
     * 바깥에서 얻은 도형(외곽 꼭짓점, 원본 픽셀 좌표)으로 segment()와 같은 모양의 결과를 만든다: 넓이·중심·평균 채도·밝기를 채우고 같은 순서로 번호를 매긴 뒤
     * 번호 이미지·타일을 그린다. 다른 도형 분할(학습 모델 등)을 같은 이름 짝짓기·점검 경로에 넣어 비교할 때 쓴다.
     */
    public Result fromPolygons(byte[] jpeg, List<List<int[]>> polygons) {
        BufferedImage img;
        try {
            img = ImageIO.read(new ByteArrayInputStream(jpeg));
        } catch (IOException e) {
            return null;
        }
        if (img == null) {
            return null;
        }
        return number(img, measure(img, polygons));
    }

    /**
     * 도형 분할 결과에 바깥 도형(학습 모델 등)을 덧붙인다. 원래 도형은 넓이·중심을 그대로 두고, 덧붙인 도형만 fromPolygons()와 같이 재서
     * 같은 순서로 번호를 다시 매긴다. 평가 도구가 학습 모델 도형으로 빈 곳을 채울 때 쓴다.
     */
    public Result withExtra(byte[] jpeg, Result own, List<List<int[]>> extra) {
        BufferedImage img;
        try {
            img = ImageIO.read(new ByteArrayInputStream(jpeg));
        } catch (IOException e) {
            return own;
        }
        if (img == null || own == null) {
            return own;
        }
        List<Segment> segs = new ArrayList<>(own.segments());
        segs.addAll(measure(img, extra));
        return number(img, segs);
    }

    private static List<Segment> measure(BufferedImage img, List<List<int[]>> polygons) {
        int w = img.getWidth(), h = img.getHeight();
        int[] raw = img.getRGB(0, 0, w, h, null, 0, w);
        List<Segment> segs = new ArrayList<>();
        for (List<int[]> poly : polygons) {
            if (poly.size() < 3) {
                continue;
            }
            Polygon p = toPolygon(poly);
            java.awt.Rectangle b = p.getBounds().intersection(new java.awt.Rectangle(0, 0, w, h));
            long n = 0, sx = 0, sy = 0;
            double satSum = 0, valSum = 0;
            for (int y = b.y; y < b.y + b.height; y++) {
                for (int x = b.x; x < b.x + b.width; x++) {
                    if (!p.contains(x + 0.5, y + 0.5)) {
                        continue;
                    }
                    int c = raw[y * w + x], r = (c >> 16) & 255, g = (c >> 8) & 255, bl = c & 255;
                    int mx = Math.max(r, Math.max(g, bl)), mn = Math.min(r, Math.min(g, bl));
                    satSum += mx == 0 ? 0 : (double) (mx - mn) / mx;
                    valSum += mx;
                    sx += x;
                    sy += y;
                    n++;
                }
            }
            if (n > 0) {
                segs.add(new Segment(0, poly, (int) n, (int) (sx / n), (int) (sy / n), satSum / n, valSum / n));
            }
        }
        return segs;
    }

    private Result number(BufferedImage img, List<Segment> segs) {
        int w = img.getWidth(), h = img.getHeight();
        segs = new ArrayList<>(segs);
        segs.sort(Comparator.comparingInt((Segment s) -> s.cy() / 40).thenComparingInt(Segment::cx));
        List<Segment> numbered = new ArrayList<>();
        for (int i = 0; i < segs.size() && i < MAX_SEGMENTS; i++) {
            Segment s = segs.get(i);
            numbered.add(new Segment(i + 1, s.pixels(), s.area(), s.cx(), s.cy(), s.sat(), s.val()));
        }
        return new Result(w, h, List.copyOf(numbered), annotate(img, numbered), tileSheet(img, numbered));
    }

    /**
     * 글자 지우기: 채널마다 5x5 열림(최솟값 뒤 최댓값)을 하면 폭 4px 이하의 밝은 획(블록 위 흰·연한 숫자와 글자)이 둘레 블록 색으로 바뀐다.
     * 배경색과 다르고(RGB 거리 60 초과) 원본보다 휘도가 40 넘게 떨어지는 픽셀이 8방향으로 이어진 덩어리 중 글자 크기(상자 긴 변 60 이하, 넓이 1,500 이하)만
     * 둘레의 검지 않은(휘도 50 이상) 픽셀 최빈색으로 칠한다. 검은 글자 획 사이 흰 틈은 둘레 흰 블록 색으로 칠해져 그대로다.
     * 블록 사이 긴 흰 구분선(긴 변 60 초과)과 흰 무대·콘솔 상자(폭이 넓어 열림에 남음)는 그대로다.
     */
    static int[] eraseText(int[] src, int[] bg, int w, int h) {
        int[] opened = maxFilter(minFilter(src, w, h, 2), w, h, 2);
        boolean[] drop = new boolean[src.length];
        for (int i = 0; i < src.length; i++) {
            // 배경색 픽셀(밝은 배경 지도에서 블록 사이 가는 틈)은 지우지 않는다: 지우면 이웃 블록이 붙는다
            int dr = ((src[i] >> 16) & 255) - bg[0], dg = ((src[i] >> 8) & 255) - bg[1], db = (src[i] & 255) - bg[2];
            drop[i] = luma(src[i]) - luma(opened[i]) > 40 && dr * dr + dg * dg + db * db > 3600;
        }
        int[] out = src.clone();
        boolean[] seen = new boolean[src.length];
        int[] queue = new int[src.length];
        for (int start = 0; start < src.length; start++) {
            if (!drop[start] || seen[start]) {
                continue;
            }
            int head = 0, tail = 0, minX = w, maxX = 0, minY = h, maxY = 0;
            queue[tail++] = start;
            seen[start] = true;
            while (head < tail) {
                int p = queue[head++], px = p % w, py = p / w;
                minX = Math.min(minX, px);
                maxX = Math.max(maxX, px);
                minY = Math.min(minY, py);
                maxY = Math.max(maxY, py);
                for (int dy = -1; dy <= 1; dy++) {
                    for (int dx = -1; dx <= 1; dx++) {
                        int nx = px + dx, ny = py + dy;
                        if (nx >= 0 && nx < w && ny >= 0 && ny < h && drop[ny * w + nx] && !seen[ny * w + nx]) {
                            seen[ny * w + nx] = true;
                            queue[tail++] = ny * w + nx;
                        }
                    }
                }
            }
            if (Math.max(maxX - minX + 1, maxY - minY + 1) > 60 || tail > 1500) {
                continue;
            }
            // 채울 색: 글자 둘레 픽셀 중 검지 않은(휘도 50 이상) 것의 최빈색(칸 사이 어두운 선 색이 섞이지 않게). 열림 값은 어두운 선에 끌려 회색이 된다
            java.util.Map<Integer, int[]> ring = new java.util.HashMap<>();
            for (int k = 0; k < tail; k++) {
                int p = queue[k], px = p % w, py = p / w;
                for (int dy = -2; dy <= 2; dy++) {
                    for (int dx = -2; dx <= 2; dx++) {
                        int nx = px + dx, ny = py + dy;
                        if (nx < 0 || nx >= w || ny < 0 || ny >= h || drop[ny * w + nx]) {
                            continue;
                        }
                        int c = src[ny * w + nx];
                        if (luma(c) < 50) { // 칸 사이 검은 선만 뺀다(진한 파랑 블록은 휘도가 80 안팎이다)
                            continue;
                        }
                        int key = ((c >> 20) & 15) << 8 | ((c >> 12) & 15) << 4 | ((c >> 4) & 15);
                        int[] a = ring.computeIfAbsent(key, x -> new int[4]);
                        a[0] += (c >> 16) & 255;
                        a[1] += (c >> 8) & 255;
                        a[2] += c & 255;
                        a[3]++;
                    }
                }
            }
            int[] best = null;
            for (int[] a : ring.values()) {
                if (best == null || a[3] > best[3]) {
                    best = a;
                }
            }
            if (best == null) {
                continue;
            }
            int fill = 0xFF000000 | (best[0] / best[3]) << 16 | (best[1] / best[3]) << 8 | (best[2] / best[3]);
            // 글자 가장자리의 번진 픽셀(채울 색보다 밝은 것)을 두 겹까지 더 칠한다. 남기면 연한 글자 자국이 블록을 가른다
            int fillLuma = luma(fill), n = tail;
            for (int ringStep = 0; ringStep < 2; ringStep++) {
                int end = n;
                for (int k = 0; k < end; k++) {
                    int p = queue[k], px = p % w, py = p / w;
                    int[][] nb = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
                    for (int[] d : nb) {
                        int nx = px + d[0], ny = py + d[1];
                        if (nx < 0 || nx >= w || ny < 0 || ny >= h || seen[ny * w + nx]) {
                            continue;
                        }
                        int c = src[ny * w + nx];
                        if (luma(c) > fillLuma + 12 && n < queue.length) {
                            seen[ny * w + nx] = true;
                            queue[n++] = ny * w + nx;
                        }
                    }
                }
            }
            for (int k = 0; k < n; k++) {
                out[queue[k]] = fill;
            }
        }
        return out;
    }

    /** 휘도(0.30R+0.59G+0.11B). 파란 블록(최댓값 255) 위 연한 숫자도 밝기 차이가 드러난다. */
    private static int luma(int c) {
        return (int) (0.30 * ((c >> 16) & 255) + 0.59 * ((c >> 8) & 255) + 0.11 * (c & 255));
    }

    /** 채널마다 (2r+1)x(2r+1) 최솟값 필터(가로·세로로 나눠 계산). */
    private static int[] minFilter(int[] src, int w, int h, int r) {
        return rankFilter(src, w, h, r, true);
    }

    private static int[] maxFilter(int[] src, int w, int h, int r) {
        return rankFilter(src, w, h, r, false);
    }

    private static int[] rankFilter(int[] src, int w, int h, int r, boolean min) {
        int[] tmp = new int[src.length], out = new int[src.length];
        for (int pass = 0; pass < 2; pass++) {
            int[] in = pass == 0 ? src : tmp, dst = pass == 0 ? tmp : out;
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    int cr = min ? 255 : 0, cg = cr, cb = cr;
                    for (int k = -r; k <= r; k++) {
                        int nx = pass == 0 ? Math.max(0, Math.min(w - 1, x + k)) : x, ny = pass == 0 ? y : Math.max(0, Math.min(h - 1, y + k));
                        int c = in[ny * w + nx];
                        int rr = (c >> 16) & 255, gg = (c >> 8) & 255, bb = c & 255;
                        if (min) {
                            cr = Math.min(cr, rr);
                            cg = Math.min(cg, gg);
                            cb = Math.min(cb, bb);
                        } else {
                            cr = Math.max(cr, rr);
                            cg = Math.max(cg, gg);
                            cb = Math.max(cb, bb);
                        }
                    }
                    dst[y * w + x] = 0xFF000000 | cr << 16 | cg << 8 | cb;
                }
            }
        }
        return out;
    }

    /** 밝거나 중간 밝기의 회색(채도 GRAY_SAT 미만). 아주 어두운(검은) 블록은 회색으로 보지 않는다. */
    private static boolean grayish(int c) {
        int r = (c >> 16) & 255, g = (c >> 8) & 255, b = c & 255;
        int mx = Math.max(r, Math.max(g, b)), mn = Math.min(r, Math.min(g, b));
        return mx >= 70 && (double) (mx - mn) / mx < GRAY_SAT;
    }

    private List<Segment> pass(int[] rgb, int[] raw, int[] bg, int w, int h, int dist) {
        boolean[] fg = new boolean[w * h];
        for (int i = 0; i < rgb.length; i++) {
            int r = (rgb[i] >> 16) & 255, g = (rgb[i] >> 8) & 255, b = rgb[i] & 255;
            int dr = r - bg[0], dg = g - bg[1], db = b - bg[2];
            fg[i] = dr * dr + dg * dg + db * db > dist * dist;
        }
        int[] key = paletteKeys(rgb, fg);
        java.util.Map<Integer, Integer> counts = new java.util.HashMap<>();
        for (int i = 0; i < key.length; i++) {
            if (fg[i]) {
                counts.merge(key[i], 1, Integer::sum);
            }
        }
        int[] owner = new int[w * h];
        List<Raw> raws = new ArrayList<>();
        for (java.util.Map.Entry<Integer, Integer> e : counts.entrySet()) {
            if (e.getValue() < MIN_KEY_PIXELS) {
                continue;
            }
            boolean[] m = new boolean[w * h];
            for (int i = 0; i < m.length; i++) {
                m[i] = fg[i] && key[i] == e.getKey();
            }
            // 색이 있거나(채도 0.3 이상) 아주 어두운 블록만 3x3 으로 닫아 잡티를 메운다. 밝은 회색 블록은 닫으면 블록 사이 1~2px 틈이 메워져 이웃 블록이 띠로 이어진다
            double satSum = 0, valSum = 0;
            int satN = 0;
            for (int i = 0; i < m.length; i++) {
                if (m[i]) {
                    int r = (rgb[i] >> 16) & 255, g = (rgb[i] >> 8) & 255, b = rgb[i] & 255;
                    int mx = Math.max(r, Math.max(g, b)), mn = Math.min(r, Math.min(g, b));
                    satSum += mx == 0 ? 0 : (double) (mx - mn) / mx;
                    valSum += mx;
                    satN++;
                }
            }
            if (satN > 0 && (satSum / satN >= 0.3 || valSum / satN < 70)) { // 색이 있거나 아주 어두운(검은) 블록
                boolean[] closed = close(m, w, h);
                // 닫기는 블록 안 잡티(다른 색 질감 픽셀)만 메우고, 원래 배경색이던 픽셀은 되돌린다: 같은 색 블록 사이 1~2px 흰 틈이
                // 메워져 블록 여러 개가 한 덩어리가 되던 문제(KSPO DOME 12~15·2~4, 2026-10-22). 블록 안 흰 숫자는 아래 구멍 메우기가 채운다.
                for (int i = 0; i < closed.length; i++) {
                    if (closed[i] && !m[i] && !fg[i]) {
                        closed[i] = false;
                    }
                }
                m = closed;
            }
            m = cutLightLines(m, raw, w, h); // 중간값 필터가 지운 1px 흰 구분선으로 같은 색 블록을 다시 나눈다
            m = fillSmallHoles(m, w, h);
            collectRaw(m, w, h, rgb, owner, raws);
        }
        List<Segment> found = buildSegments(owner, raws, fg, w, h, dist == BG_DISTANCE);
        return dropOutsideCluster(dropStageLike(found));
    }

    /**
     * 색을 가리지 않고 배경이 아닌 픽셀이 이어진 덩어리를 도형 후보로 만든다. 돔 경기장 안쪽의 작은 블록은 큰 흰 숫자가 블록을 거의 덮어 블록 색 픽셀이
     * 가장자리 몇 줄뿐이라 색별로는 잡히지 않지만, 블록 사이 틈은 배경색이라 '배경이 아닌 덩어리'로는 블록 하나가 그대로 나온다. 이미 찾은 도형과 겹치지
     * 않는 것만 보탠다(faintExtras).
     */
    /**
     * 색 무관 덩어리 중 이미 찾은 도형과 실제로 겹치지 않는 것(겹친 넓이가 작은 쪽의 20% 이하)만 보탠다. 부채꼴로 비스듬히 놓인 돔 블록은 경계 상자끼리
     * 크게 겹치므로 faintExtras 의 상자 비교 대신 다각형 넓이로 비교한다. 크기는 기준 중앙값의 0.1~2.5배.
     */
    /** cand 중 중심이 base 의 블록 크기(중앙값 0.4~2.5배) 도형들이 모인 상자 안에 있는 것(지도 아래 범례 줄·안내문은 뺀다). */
    static List<Segment> insideBlocks(List<Segment> base, List<Segment> cand) {
        if (base.size() < 6 || cand.isEmpty()) {
            return cand;
        }
        int[] areas = typicalAreas(base);
        double median = areas[areas.length / 2];
        int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, maxX = 0, maxY = 0;
        for (Segment sg : base) {
            if (sg.area() >= median * 0.4 && sg.area() <= median * 2.5) {
                minX = Math.min(minX, sg.cx());
                maxX = Math.max(maxX, sg.cx());
                minY = Math.min(minY, sg.cy());
                maxY = Math.max(maxY, sg.cy());
            }
        }
        List<Segment> out = new ArrayList<>();
        for (Segment c : cand) {
            if (c.cx() >= minX && c.cx() <= maxX && c.cy() >= minY && c.cy() <= maxY) {
                out.add(c);
            }
        }
        return out;
    }

    static List<Segment> blockExtras(List<Segment> base, List<Segment> cand) {
        if (base.size() < 6) {
            return List.of();
        }
        int[] areas = typicalAreas(base);
        int median = areas[areas.length / 2];
        List<java.awt.geom.Area> polys = new ArrayList<>();
        for (Segment b : base) {
            polys.add(new java.awt.geom.Area(toPolygon(b.pixels())));
        }
        List<Segment> extra = new ArrayList<>();
        for (Segment c : cand) {
            if (c.area() < median * 0.1 || c.area() > median * 2.5) {
                continue;
            }
            java.awt.geom.Area ca = new java.awt.geom.Area(toPolygon(c.pixels()));
            double cArea = Math.abs(shoelaceArea(c.pixels()));
            boolean overlaps = false;
            for (int i = 0; i < polys.size() && !overlaps; i++) {
                java.awt.geom.Area ix = new java.awt.geom.Area(ca);
                ix.intersect(polys.get(i));
                double smaller = Math.min(cArea, Math.abs(shoelaceArea(base.get(i).pixels())));
                overlaps = !ix.isEmpty() && areaOf(ix) > 0.2 * smaller;
            }
            if (!overlaps) {
                extra.add(c);
                polys.add(ca);
                base = new ArrayList<>(base);
                base.add(c);
            }
        }
        return extra;
    }

    /** java.awt.geom.Area 의 넓이(다각형 경로를 따라 신발끈 공식). */
    private static double areaOf(java.awt.geom.Area a) {
        double sum = 0, x0 = 0, y0 = 0, px = 0, py = 0;
        double[] c = new double[6];
        for (java.awt.geom.PathIterator it = a.getPathIterator(null); !it.isDone(); it.next()) {
            int t = it.currentSegment(c);
            if (t == java.awt.geom.PathIterator.SEG_MOVETO) {
                x0 = px = c[0];
                y0 = py = c[1];
            } else if (t == java.awt.geom.PathIterator.SEG_LINETO) {
                sum += px * c[1] - c[0] * py;
                px = c[0];
                py = c[1];
            } else if (t == java.awt.geom.PathIterator.SEG_CLOSE) {
                sum += px * y0 - x0 * py;
                px = x0;
                py = y0;
            }
        }
        return Math.abs(sum) / 2;
    }

    /**
     * 색 무관 덩어리 중 블록다운 것만: 외곽선 넓이의 70% 이상이 채워져 있고(글자 단어 덩어리는 획 사이가 비어 있다) 중심이 이미 찾은 도형들의
     * 경계 상자 안에 있다(지도 위아래 안내문 제외).
     */
    static List<Segment> solidInside(List<Segment> cand, List<Segment> base) {
        if (base.isEmpty()) {
            return List.of();
        }
        int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE;
        for (Segment b : base) {
            for (int[] p : b.pixels()) {
                minX = Math.min(minX, p[0]);
                maxX = Math.max(maxX, p[0]);
                minY = Math.min(minY, p[1]);
                maxY = Math.max(maxY, p[1]);
            }
        }
        List<Segment> out = new ArrayList<>();
        for (Segment c : cand) {
            double outline = Math.abs(shoelaceArea(c.pixels()));
            if (outline > 0 && c.area() >= 0.7 * outline && c.cx() >= minX && c.cx() <= maxX && c.cy() >= minY && c.cy() <= maxY) {
                out.add(c);
            }
        }
        return out;
    }

    private List<Segment> anyColorPass(int[] rgb, int[] bg, int w, int h, int dist) {
        // 중간값 필터 전 원본에서, 배경과 확실히 다른 픽셀만(dist) 고른 뒤 1px 깎는다. 블록 사이 1~2px 틈이 번져 끊긴 점선이 되어도 이렇게 하면 끊어진다
        boolean[] fg = new boolean[w * h];
        for (int i = 0; i < rgb.length; i++) {
            int dr = ((rgb[i] >> 16) & 255) - bg[0], dg = ((rgb[i] >> 8) & 255) - bg[1], db = (rgb[i] & 255) - bg[2];
            fg[i] = dr * dr + dg * dg + db * db > dist * dist;
        }
        fg = erode(fg, w, h);
        int[] owner = new int[w * h];
        List<Raw> raws = new ArrayList<>();
        collectRaw(fillSmallHoles(fg, w, h), w, h, rgb, owner, raws);
        return dropOutsideCluster(dropStageLike(buildSegments(owner, raws, fg, w, h, true)));
    }

    /**
     * 전경 픽셀의 색 묶음 번호. 색을 고정 칸(24단계)으로 자르면 한 블록의 색이 칸 경계에 걸칠 때 블록이 얼룩처럼 둘로 갈라진다(고척돔 보라 블록 등).
     * 그래서 많이 쓰인 색부터 대표색을 정하고(8단계 칸의 평균색), 대표색과 PALETTE_DIST 안의 칸은 그 대표색에 묶는다. 키는 대표색 번호+1(배경은 0).
     */
    static int[] paletteKeys(int[] rgb, boolean[] fg) {
        int[] count = new int[32768];
        long[] sr = new long[32768], sg = new long[32768], sb = new long[32768];
        int[] bin = new int[rgb.length];
        for (int i = 0; i < rgb.length; i++) {
            int r = (rgb[i] >> 16) & 255, g = (rgb[i] >> 8) & 255, b = rgb[i] & 255;
            int k = (r >> 3) * 1024 + (g >> 3) * 32 + (b >> 3);
            bin[i] = k;
            if (fg[i]) {
                count[k]++;
                sr[k] += r;
                sg[k] += g;
                sb[k] += b;
            }
        }
        Integer[] order = new Integer[32768];
        for (int k = 0; k < order.length; k++) {
            order[k] = k;
        }
        Arrays.sort(order, (a, b) -> Integer.compare(count[b], count[a]));
        List<int[]> peaks = new ArrayList<>();
        int[] peakOf = new int[32768];
        Arrays.fill(peakOf, -1);
        for (int k : order) {
            if (count[k] == 0) {
                break;
            }
            int r = (int) (sr[k] / count[k]), g = (int) (sg[k] / count[k]), b = (int) (sb[k] / count[k]);
            int best = -1, bestD = PALETTE_DIST * PALETTE_DIST;
            for (int p = 0; p < peaks.size(); p++) {
                int[] c = peaks.get(p);
                int d = (r - c[0]) * (r - c[0]) + (g - c[1]) * (g - c[1]) + (b - c[2]) * (b - c[2]);
                if (d <= bestD) {
                    bestD = d;
                    best = p;
                }
            }
            if (best < 0) {
                best = peaks.size();
                peaks.add(new int[]{r, g, b});
            }
            peakOf[k] = best;
        }
        int[] key = new int[rgb.length];
        for (int i = 0; i < rgb.length; i++) {
            key[i] = fg[i] ? peakOf[bin[i]] + 1 : 0;
        }
        return key;
    }

    /**
     * 배경과 대비가 아주 낮은 연한 블록(페이드된 2F 블록 등)은 기본 문턱에서 빠진다. 낮은 문턱으로 한 번 더 나눈 결과 중 이미 찾은 도형과 겹치지 않고
     * 크기가 찾은 도형들과 비슷한 것(중앙값의 minRatio~2.5배)만 보탠다.
     */
    static List<Segment> faintExtras(List<Segment> base, List<Segment> faint, double minRatio) {
        if (base.size() < 6) {
            return List.of();
        }
        int[] areas = typicalAreas(base);
        int median = areas[areas.length / 2];
        List<Polygon> polys = new ArrayList<>();
        for (Segment b : base) {
            polys.add(toPolygon(b.pixels()));
        }
        List<Segment> extra = new ArrayList<>();
        for (Segment f : faint) {
            if (f.area() < median * minRatio || f.area() > median * 2.5) {
                continue;
            }
            boolean overlaps = false;
            Polygon fp = toPolygon(f.pixels());
            for (int i = 0; i < polys.size() && !overlaps; i++) {
                Polygon bp = polys.get(i);
                java.awt.Rectangle ix = bp.getBounds().intersection(fp.getBounds());
                double inter = ix.isEmpty() ? 0 : (double) ix.width * ix.height;
                double smaller = Math.min(bp.getBounds().width * (double) bp.getBounds().height, fp.getBounds().width * (double) fp.getBounds().height);
                overlaps = bp.contains(f.cx(), f.cy()) || fp.contains(base.get(i).cx(), base.get(i).cy()) || inter > 0.15 * smaller;
            }
            if (!overlaps) {
                extra.add(f);
            }
        }
        return extra;
    }

    /** 채널별 3x3 중간값 필터(질감 제거). 5x5 는 블록 사이 2px 틈을 지워 이웃 블록이 한 덩어리가 되므로 3x3 으로 한다. */
    static int[] medianFilter(int[] src, int w, int h) {
        int[] out = new int[src.length];
        int[] r = new int[9], g = new int[9], b = new int[9];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int n = 0;
                for (int dy = -1; dy <= 1; dy++) {
                    int yy = Math.min(h - 1, Math.max(0, y + dy));
                    for (int dx = -1; dx <= 1; dx++) {
                        int v = src[yy * w + Math.min(w - 1, Math.max(0, x + dx))];
                        r[n] = (v >> 16) & 255;
                        g[n] = (v >> 8) & 255;
                        b[n] = v & 255;
                        n++;
                    }
                }
                Arrays.sort(r);
                Arrays.sort(g);
                Arrays.sort(b);
                out[y * w + x] = (r[4] << 16) | (g[4] << 8) | b[4];
            }
        }
        return out;
    }

    /**
     * 배경색: 이미지에서 가장 많이 쓰인 색(색을 16단계로 묶은 최빈 칸의 평균색). 가장자리 색을 쓰면 지도 주변에 어두운 페이지 여백이 있을 때
     * 흰 지도 판 전체를 도형으로 오인한다.
     */
    static int[] dominantColor(int[] rgb) {
        return dominantColor(rgb, 0, 0);
    }

    static int[] dominantColor(int[] rgb, int w, int h) {
        int[] count = new int[4096];
        long[] sr = new long[4096], sg = new long[4096], sb = new long[4096];
        for (int v : rgb) {
            int r = (v >> 16) & 255, g = (v >> 8) & 255, b = v & 255;
            int k = (r >> 4) * 256 + (g >> 4) * 16 + (b >> 4);
            count[k]++;
            sr[k] += r;
            sg[k] += g;
            sb[k] += b;
        }
        int best = 0;
        for (int k = 1; k < 4096; k++) {
            if (count[k] > count[best]) {
                best = k;
            }
        }
        // 가장 많은 색이 채도 높은 색이면(좌석 블록과 같은 색의 바깥 테두리, 멜론 212918 분홍) 좌석표가 흰 판 위에 있을 수 있다:
        // 채도 낮은 색이 전체의 15% 이상이고 그 색의 60% 이상이 한 덩어리로 이어진 큰 판(이미지의 10% 이상)이면 그 색을 배경으로 본다.
        // 흰 블록이 보라 바탕에 흩어진 지도(멜론 207177)는 흰색이 여러 덩어리라 바꾸지 않는다
        if (w > 0 && saturation(best) >= 0.35) {
            int lowBest = -1;
            for (int k = 0; k < 4096; k++) {
                if (saturation(k) < 0.15 && (lowBest < 0 || count[k] > count[lowBest])) {
                    lowBest = k;
                }
            }
            if (lowBest >= 0 && count[lowBest] >= rgb.length * 0.15) {
                int panel = largestRegion(rgb, w, h, lowBest);
                if (panel >= count[lowBest] * 0.6 && panel >= rgb.length * 0.10) {
                    best = lowBest;
                }
            }
        }
        int c = Math.max(1, count[best]);
        return new int[]{(int) (sr[best] / c), (int) (sg[best] / c), (int) (sb[best] / c)};
    }

    /** 색 키가 key 인 픽셀의 4방향 연결 덩어리 중 가장 큰 것의 픽셀 수. */
    private static int largestRegion(int[] rgb, int w, int h, int key) {
        boolean[] seen = new boolean[rgb.length];
        int[] queue = new int[rgb.length];
        int best = 0;
        for (int start = 0; start < rgb.length; start++) {
            if (seen[start] || colorKey(rgb[start]) != key) {
                continue;
            }
            int head = 0, tail = 0;
            queue[tail++] = start;
            seen[start] = true;
            while (head < tail) {
                int p = queue[head++];
                int x = p % w;
                int[] nb = {x > 0 ? p - 1 : -1, x < w - 1 ? p + 1 : -1, p - w, p + w};
                for (int q : nb) {
                    if (q >= 0 && q < rgb.length && !seen[q] && colorKey(rgb[q]) == key) {
                        seen[q] = true;
                        queue[tail++] = q;
                    }
                }
            }
            best = Math.max(best, tail);
        }
        return best;
    }

    private static int colorKey(int v) {
        return (((v >> 16) & 255) >> 4) * 256 + (((v >> 8) & 255) >> 4) * 16 + ((v & 255) >> 4);
    }

    /** 4096칸 색 키(각 채널 상위 4비트)의 채도(HSV). */
    private static double saturation(int key) {
        int r = (key >> 8) * 16 + 8, g = ((key >> 4) & 15) * 16 + 8, b = (key & 15) * 16 + 8;
        int mx = Math.max(r, Math.max(g, b)), mn = Math.min(r, Math.min(g, b));
        return mx == 0 ? 0 : (double) (mx - mn) / mx;
    }

    private static int[] borderMedian(int[] rgb, int w, int h) {
        int ring = 6;
        List<int[]> px = new ArrayList<>();
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                if (y < ring || y >= h - ring || x < ring || x >= w - ring) {
                    int v = rgb[y * w + x];
                    px.add(new int[]{(v >> 16) & 255, (v >> 8) & 255, v & 255});
                }
            }
        }
        int[] out = new int[3];
        for (int c = 0; c < 3; c++) {
            int[] vals = new int[px.size()];
            for (int i = 0; i < vals.length; i++) {
                vals[i] = px.get(i)[c];
            }
            Arrays.sort(vals);
            out[c] = vals[vals.length / 2];
        }
        return out;
    }

    /** 3x3 닫기(팽창 뒤 침식). 5x5 로 하면 블록 사이 1~2px 틈(촘촘히 쌓인 같은 색 블록)까지 메워 한 덩어리가 된다. */
    static boolean[] close(boolean[] m, int w, int h) {
        return erode(dilate(m, w, h), w, h);
    }

    /** 바깥(이미지 가장자리)과 이어지지 않은 작은 구멍(블록 안의 숫자·글자 자리)을 메운다. 구멍이 가장자리를 파고들어 외곽선이 우글거리는 것을 막는다. */
    /**
     * 같은 색 블록이 1px 안팎의 밝은 구분선으로만 나뉜 지도(KSPO DOME 1층 12~15·2~4, 2026-10-22)는 중간값 필터·닫기에서 선이 지워져 블록 여러 개가
     * 한 덩어리가 된다. 덩어리마다 원본(필터 전) 픽셀에서 블록보다 훨씬 밝은 픽셀(구분선·흰 글자)을 빼 보고, 그것만으로 덩어리가 블록 크기의 조각
     * 2~6개(조각마다 덩어리의 12% 이상, 짧은 변 12px 이상)로 갈라지면 갈라진 쪽을 쓴다. 흰 숫자는 블록을 가로지르지 않아 구멍으로 남고 뒤의
     * 구멍 메우기가 채운다. 좌석 줄무늬처럼 가는 조각으로만 갈라지면 그대로 둔다.
     */
    static boolean[] cutLightLines(boolean[] m, int[] raw, int w, int h) {
        boolean[] out = m.clone();
        int[] label = new int[m.length];
        int[] queue = new int[m.length];
        int next = 0;
        for (int start = 0; start < m.length; start++) {
            if (!m[start] || label[start] != 0) {
                continue;
            }
            next++;
            int tail = 0, head = 0;
            queue[tail++] = start;
            label[start] = next;
            while (head < tail) {
                int p = queue[head++];
                int x = p % w;
                int[] nb = {x > 0 ? p - 1 : -1, x < w - 1 ? p + 1 : -1, p - w, p + w};
                for (int q : nb) {
                    if (q >= 0 && q < m.length && m[q] && label[q] == 0) {
                        label[q] = next;
                        queue[tail++] = q;
                    }
                }
            }
            if (tail < 400) {
                continue;
            }
            int[] comp = java.util.Arrays.copyOf(queue, tail);
            int[] vals = new int[tail];
            for (int i = 0; i < tail; i++) {
                vals[i] = maxChannel(raw[comp[i]]);
            }
            int[] sorted = vals.clone();
            java.util.Arrays.sort(sorted);
            int blockV = sorted[tail / 2];
            if (blockV > 200) { // 밝은 블록은 흰 선과 구분이 안 된다
                continue;
            }
            boolean[] cut = new boolean[m.length];
            int cutCount = 0;
            for (int i = 0; i < tail; i++) {
                if (vals[i] >= 170 && vals[i] - blockV >= 50) {
                    cut[comp[i]] = true;
                    cutCount++;
                }
            }
            if (cutCount == 0) {
                continue;
            }
            // 자른 뒤 조각 나누기
            int[] sub = new int[m.length];
            List<int[]> parts = new ArrayList<>();
            for (int i = 0; i < tail; i++) {
                int s0 = comp[i];
                if (cut[s0] || sub[s0] != 0) {
                    continue;
                }
                int id = parts.size() + 1;
                int h2 = 0, t2 = 0;
                int[] q2 = new int[tail];
                q2[t2++] = s0;
                sub[s0] = id;
                int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, maxX = 0, maxY = 0;
                while (h2 < t2) {
                    int p = q2[h2++];
                    int x = p % w, y = p / w;
                    minX = Math.min(minX, x);
                    maxX = Math.max(maxX, x);
                    minY = Math.min(minY, y);
                    maxY = Math.max(maxY, y);
                    int[] nb = {x > 0 ? p - 1 : -1, x < w - 1 ? p + 1 : -1, p - w, p + w};
                    for (int q : nb) {
                        if (q >= 0 && q < m.length && label[q] == next && !cut[q] && sub[q] == 0) {
                            sub[q] = id;
                            q2[t2++] = q;
                        }
                    }
                }
                parts.add(new int[]{id, t2, Math.min(maxX - minX + 1, maxY - minY + 1)});
            }
            int big = 0;
            boolean thin = false;
            for (int[] pt : parts) {
                if (pt[1] >= tail * 0.12) {
                    big++;
                    thin |= pt[2] < 12;
                }
            }
            if (big < 2 || big > 6 || thin) {
                continue;
            }
            // 큰 조각만 남기고(작은 조각·선 픽셀은 빼고) 흰 글자 구멍은 뒤에서 메운다
            java.util.Set<Integer> keep = new java.util.HashSet<>();
            for (int[] pt : parts) {
                if (pt[1] >= tail * 0.12) {
                    keep.add(pt[0]);
                }
            }
            for (int i = 0; i < tail; i++) {
                int p = comp[i];
                out[p] = !cut[p] && keep.contains(sub[p]);
            }
        }
        return out;
    }

    private static int maxChannel(int c) {
        return Math.max((c >> 16) & 255, Math.max((c >> 8) & 255, c & 255));
    }

    static boolean[] fillSmallHoles(boolean[] m, int w, int h) {
        boolean[] out = m.clone();
        boolean[] seen = new boolean[m.length];
        int[] queue = new int[m.length];
        for (int start = 0; start < m.length; start++) {
            if (m[start] || seen[start]) {
                continue;
            }
            int head = 0, tail = 0;
            queue[tail++] = start;
            seen[start] = true;
            boolean border = false;
            while (head < tail) {
                int p = queue[head++];
                int x = p % w, y = p / w;
                if (x == 0 || y == 0 || x == w - 1 || y == h - 1) {
                    border = true;
                }
                int[] nb = {p - 1, p + 1, p - w, p + w};
                for (int q : nb) {
                    if (q < 0 || q >= m.length || m[q] || seen[q]) {
                        continue;
                    }
                    if ((q == p - 1 && x == 0) || (q == p + 1 && x == w - 1)) {
                        continue;
                    }
                    seen[q] = true;
                    queue[tail++] = q;
                }
            }
            if (!border && tail <= MAX_HOLE) {
                for (int i = 0; i < tail; i++) {
                    out[queue[i]] = true;
                }
            }
        }
        return out;
    }

    private static boolean[] dilate(boolean[] m, int w, int h) {
        boolean[] tmp = new boolean[m.length];
        boolean[] out = new boolean[m.length];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                boolean v = false;
                for (int dx = -1; dx <= 1 && !v; dx++) {
                    int nx = x + dx;
                    v = nx >= 0 && nx < w && m[y * w + nx];
                }
                tmp[y * w + x] = v;
            }
        }
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                boolean v = false;
                for (int dy = -1; dy <= 1 && !v; dy++) {
                    int ny = y + dy;
                    v = ny >= 0 && ny < h && tmp[ny * w + x];
                }
                out[y * w + x] = v;
            }
        }
        return out;
    }

    private static boolean[] erode(boolean[] m, int w, int h) {
        boolean[] tmp = new boolean[m.length];
        boolean[] out = new boolean[m.length];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                boolean v = true;
                for (int dx = -1; dx <= 1 && v; dx++) {
                    int nx = x + dx;
                    v = nx >= 0 && nx < w && m[y * w + nx];
                }
                tmp[y * w + x] = v;
            }
        }
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                boolean v = true;
                for (int dy = -1; dy <= 1 && v; dy++) {
                    int ny = y + dy;
                    v = ny >= 0 && ny < h && tmp[ny * w + x];
                }
                out[y * w + x] = v;
            }
        }
        return out;
    }

    /**
     * 채도가 낮은 밝기 90 이상의 회색이고 도형 크기 중앙값의 2.5배를 넘는 큰 구조물(무대·돌출 무대·통로)은 좌석 블록 후보에서 뺀다. 검은색 큰 도형은 남긴다.
     * 연한 회색 좌석 블록(예: 2F 구역)은 중앙값 크기라 남는다.
     */
    /** 크기 기준(중앙값)에 쓸 넓이들(오름차순). 작은 블록 예외로 들어온 조각은 빼서 기준이 작은 조각 쪽으로 끌려가지 않게 한다(없으면 전부). */
    static int[] typicalAreas(List<Segment> found) {
        int[] big = found.stream().filter(s -> s.area() >= MIN_AREA && minSide(s) >= MIN_SIDE).mapToInt(Segment::area).sorted().toArray();
        return big.length > 0 ? big : found.stream().mapToInt(Segment::area).sorted().toArray();
    }

    private static int minSide(Segment s) {
        int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE;
        for (int[] p : s.pixels()) {
            minX = Math.min(minX, p[0]);
            maxX = Math.max(maxX, p[0]);
            minY = Math.min(minY, p[1]);
            maxY = Math.max(maxY, p[1]);
        }
        return Math.min(maxX - minX, maxY - minY) + 1;
    }

    /** 외곽선 넓이가 실제 픽셀 수의 1.5배를 넘는다(휘거나 오목한 띠를 볼록 껍질로 감싼 도형). 이런 도형 안에는 다른 블록이 들어 있을 수 있다. */
    static boolean loose(Segment s) {
        return Math.abs(shoelaceArea(s.pixels())) > s.area() * 1.5;
    }

    /**
     * 좌석 블록 대부분(절반 이상)이 흰색인 지도의 크고 꽉 찬 흰 블록(KSPO DOME 플로어 A·B·D)은 구조물이 아니라 좌석이다.
     * 흰 무대가 섞여 들어와도 타일 글자(STAGE)로 걸러진다.
     */
    private static boolean whiteSeatBlock(Segment sg, List<Segment> found, double median) {
        if (sg.val() < 225 || sg.area() > median * 6 || loose(sg)) {
            return false;
        }
        long white = found.stream().filter(s -> s.sat() < 0.2 && s.val() >= 225).count();
        return white * 2 >= found.size();
    }

    static List<Segment> dropStageLike(List<Segment> found) {
        if (found.size() < 5) {
            return found;
        }
        int[] areas = typicalAreas(found);
        double median = areas[areas.length / 2];
        List<Segment> out = new ArrayList<>();
        for (Segment sg : found) {
            if (sg.sat() < 0.2 && sg.val() >= 90 && sg.area() > median * 2.5 && !whiteSeatBlock(sg, found, median)) { // 검은색 큰 블록(i-dle F3·F4·F5)은 남기고 타일 글자(STAGE 여부)로 가른다
                continue;
            }
            if (sg.sat() < 0.2 && sg.area() > median * 2.5 && loose(sg)) { // 휘어진 어두운 회색 통로·구조물(고척돔): 외곽선이 실제 픽셀보다 훨씬 넓다. 꽉 찬 검은 블록은 남는다
                continue;
            }
            out.add(sg);
        }
        return out;
    }

    /**
     * 좌석 블록 크기(넓이가 중앙값의 0.4~2.5배)인 도형들이 모인 영역을 지도로 보고, 그 영역(둘레 12% 여유) 밖에 있는 도형(지도 위 안내 글자·버튼, 블록보다 큰 도형은 상자도 영역 밖일 때만)과
     * 영역의 60% 이상을 덮는 도형(지도를 둘러싼 흰 패널)을 뺀다.
     */
    static List<Segment> dropOutsideCluster(List<Segment> found) {
        if (found.size() < 8) {
            return found;
        }
        int[] areas = typicalAreas(found);
        double median = areas[areas.length / 2];
        int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, maxX = 0, maxY = 0, n = 0;
        for (Segment sg : found) {
            if (sg.area() >= median * 0.4 && sg.area() <= median * 2.5) {
                n++;
                for (int[] p : sg.pixels()) {
                    minX = Math.min(minX, p[0]);
                    maxX = Math.max(maxX, p[0]);
                    minY = Math.min(minY, p[1]);
                    maxY = Math.max(maxY, p[1]);
                }
            }
        }
        if (n < 6) {
            return found;
        }
        double mx = (maxX - minX) * 0.12, my = (maxY - minY) * 0.12;
        double bw = maxX - minX, bh = maxY - minY;
        List<Segment> out = new ArrayList<>();
        for (Segment sg : found) {
            boolean inside = sg.cx() >= minX - mx && sg.cx() <= maxX + mx && sg.cy() >= minY - my && sg.cy() <= maxY + my;
            int sx0 = Integer.MAX_VALUE, sx1 = 0, sy0 = Integer.MAX_VALUE, sy1 = 0;
            for (int[] p : sg.pixels()) {
                sx0 = Math.min(sx0, p[0]);
                sx1 = Math.max(sx1, p[0]);
                sy0 = Math.min(sy0, p[1]);
                sy1 = Math.max(sy1, p[1]);
            }
            boolean panel = (sx1 - sx0) >= bw * 0.6 && (sy1 - sy0) >= bh * 0.6;
            // 블록보다 큰 도형은 중심이 영역 밖이어도 상자가 영역에 걸치면 남긴다(207407 2층 C1~C3: 큰 블록이 지도 아래 끝에 있어 블록 크기 도형 영역보다 아래로 나간다)
            boolean bigTouching = !inside && sg.area() > median * 2.5 && sx1 >= minX - mx && sx0 <= maxX + mx && sy1 >= minY - my && sy0 <= maxY + my;
            if ((inside || bigTouching) && !panel) {
                out.add(sg);
            }
        }
        return out;
    }

    /** 점검용(테스트에서만 읽는다): 마지막 분할의 요소 번호 지도와 합친 뒤 도형 번호 지도. */
    static volatile int[] lastRawOwner;
    static volatile int[] lastGroupMap;

    /** 같은 색 묶음의 연결 요소 하나(합치기 전). sat 은 평균 채도(0~1): 회색·검은색·흰색은 낮다. */
    private record Raw(int[] pixels, double sat, double val) {}

    /** 색 묶음 하나의 연결 요소(8방향)들을 모은다. 너무 작은 것(잡티)은 버린다. owner 에는 요소 번호(1부터)를 적는다. */
    private static void collectRaw(boolean[] m, int w, int h, int[] rgb, int[] owner, List<Raw> raws) {
        boolean[] seen = new boolean[m.length];
        int[] queue = new int[m.length];
        for (int start = 0; start < m.length; start++) {
            if (!m[start] || seen[start]) {
                continue;
            }
            int head = 0, tail = 0;
            queue[tail++] = start;
            seen[start] = true;
            while (head < tail) {
                int p = queue[head++];
                int px = p % w, py = p / w;
                for (int dy = -1; dy <= 1; dy++) {
                    for (int dx = -1; dx <= 1; dx++) {
                        int nx = px + dx, ny = py + dy;
                        if (nx >= 0 && nx < w && ny >= 0 && ny < h) {
                            int q = ny * w + nx;
                            if (m[q] && !seen[q]) {
                                seen[q] = true;
                                queue[tail++] = q;
                            }
                        }
                    }
                }
            }
            if (tail < MIN_COMPONENT) {
                continue;
            }
            int[] px = Arrays.copyOf(queue, tail);
            double sat = 0, val = 0;
            for (int p : px) {
                int r = (rgb[p] >> 16) & 255, g = (rgb[p] >> 8) & 255, b = rgb[p] & 255;
                int mx = Math.max(r, Math.max(g, b)), mn = Math.min(r, Math.min(g, b));
                sat += mx == 0 ? 0 : (double) (mx - mn) / mx;
                val += mx;
            }
            raws.add(new Raw(px, sat / tail, val / tail));
            int id = raws.size();
            for (int p : px) {
                if (owner[p] == 0) {
                    owner[p] = id;
                }
            }
        }
    }

    /**
     * 두 요소를 합친 모양이 한 좌석 블록답게 거의 볼록(두 넓이의 합이 합친 볼록 껍질의 50% 이상)하고, 둘 다 가는 선·점선(짧은 변 7px 미만, 예: 휠체어석
     * 표시)이 아닐 때만 true. 점선이 여러 블록을 이어 붙여 한 덩어리가 되는 것을 막는다.
     */
    private static boolean compactUnion(Raw a, Raw b, int w) {
        if (thin(a, w) || thin(b, w)) {
            return false;
        }
        List<int[]> pts = new ArrayList<>(a.pixels().length + b.pixels().length);
        for (int p : a.pixels()) {
            pts.add(new int[]{p % w, p / w});
        }
        for (int p : b.pixels()) {
            pts.add(new int[]{p % w, p / w});
        }
        List<int[]> hull = convexHull(pts);
        double ha = Math.abs(shoelace(hull));
        return ha > 0 && (a.pixels().length + b.pixels().length) >= ha * 0.5;
    }

    private static boolean thin(Raw r, int w) {
        int minX = Integer.MAX_VALUE, maxX = 0, minY = Integer.MAX_VALUE, maxY = 0;
        for (int p : r.pixels()) {
            int x = p % w, y = p / w;
            minX = Math.min(minX, x);
            maxX = Math.max(maxX, x);
            minY = Math.min(minY, y);
            maxY = Math.max(maxY, y);
        }
        return Math.min(maxX - minX + 1, maxY - minY + 1) < 7;
    }

    private static int find(int[] parent, int x) {
        while (parent[x] != x) {
            parent[x] = parent[parent[x]];
            x = parent[x];
        }
        return x;
    }

    /**
     * 같은 좌석 블록이 색으로 갈라진 것(예: 진한 빨강 VIP 부분 + 주황 일반석 부분)을 하나로 합친다: 둘 다 채도가 높고(회색·검은 무대·흰 글자 제외)
     * 경계가 맞닿은 길이가 충분하면 같은 도형으로 본다. 합친 뒤에 크기 조건을 보고 외곽선을 따라가 Segment 로 만든다.
     */
    private static List<Segment> buildSegments(int[] owner, List<Raw> raws, boolean[] fg, int w, int h, boolean allowSmall) {
        int n = raws.size();
        // 배경 그라데이션이 만든 거대한 덩어리는 합치기에서 뺀다(블록과 색이 비슷하면 블록까지 한 덩어리가 돼 통째로 버려진다)
        int maxMergeRaw = (int) ((long) w * h * MERGE_MAX_RAW_RATIO);
        int[] parent = new int[n + 1];
        for (int i = 0; i <= n; i++) {
            parent[i] = i;
        }
        java.util.Map<Long, Integer> contact = new java.util.HashMap<>();
                // 블록 안 두 색 사이에는 배경과 섞인 얇은 경계가 있어 3px 거리까지 맞닿은 것으로 본다(옆 블록과는 간격이 더 넓다)
        int[][] offs = {{1, 0}, {0, 1}, {2, 0}, {0, 2}, {1, 1}, {-1, 1}, {3, 0}, {0, 3}, {2, 2}, {-2, 2}};
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int a = owner[y * w + x];
                if (a == 0) {
                    continue;
                }
                for (int[] o : offs) {
                    int nx = x + o[0], ny = y + o[1];
                    if (nx < 0 || nx >= w || ny < 0 || ny >= h) {
                        continue;
                    }
                    int b = owner[ny * w + nx];
                    if (b == 0 || b == a) {
                        continue;
                    }
                    // 두 점 사이에 배경이 끼어 있으면(간격이 있는 이웃 블록) 맞닿은 것이 아니다. 사이가 모두 도형 색(경계 번짐 포함)일 때만 센다
                    int steps = Math.max(Math.abs(o[0]), Math.abs(o[1]));
                    boolean solid = true;
                    for (int k = 1; k < steps && solid; k++) {
                        solid = fg[(y + o[1] * k / steps) * w + (x + o[0] * k / steps)];
                    }
                    if (solid) {
                        contact.merge((long) Math.min(a, b) * 1_000_000L + Math.max(a, b), 1, Integer::sum);
                    }
                }
            }
        }
        for (java.util.Map.Entry<Long, Integer> e : contact.entrySet()) {
            int a = (int) (e.getKey() / 1_000_000L), b = (int) (e.getKey() % 1_000_000L);
            int smaller = Math.min(raws.get(a - 1).pixels().length, raws.get(b - 1).pixels().length);
            int larger = Math.max(raws.get(a - 1).pixels().length, raws.get(b - 1).pixels().length);
            if (larger <= maxMergeRaw && smaller >= MERGE_MIN_AREA && e.getValue() >= MERGE_CONTACT && e.getValue() >= MERGE_RATIO * smaller
                    && raws.get(a - 1).sat() >= MERGE_SAT && raws.get(b - 1).sat() >= MERGE_SAT
                    // 밝기가 크게 다른 두 색(밝은 블록과 그 둘레의 진한 테두리·틈)은 한 블록이 아니다. 테두리를 통해 이웃 블록끼리 이어지는 것을 막는다
                    && Math.min(raws.get(a - 1).val(), raws.get(b - 1).val()) >= 0.55 * Math.max(raws.get(a - 1).val(), raws.get(b - 1).val())
                    && compactUnion(raws.get(a - 1), raws.get(b - 1), w)) {
                parent[find(parent, a)] = find(parent, b);
            }
        }
        int[] grp = new int[w * h];
        java.util.Map<Integer, List<Integer>> members = new java.util.LinkedHashMap<>();
        for (int i = 1; i <= n; i++) {
            members.computeIfAbsent(find(parent, i), k -> new ArrayList<>()).add(i);
        }
        List<Segment> out = new ArrayList<>();
        int gid = 0;
        lastRawOwner = owner;
        lastGroupMap = grp;
        for (List<Integer> ms : members.values()) {
            gid++;
            long sumX = 0, sumY = 0;
            double satSum = 0, valSum = 0;
            int area = 0, minX = w, maxX = 0, minY = h, maxY = 0, first = Integer.MAX_VALUE;
            for (int rid : ms) {
                satSum += raws.get(rid - 1).sat() * raws.get(rid - 1).pixels().length;
                valSum += raws.get(rid - 1).val() * raws.get(rid - 1).pixels().length;
                for (int p : raws.get(rid - 1).pixels()) {
                    if (grp[p] != 0) {
                        continue;
                    }
                    grp[p] = gid;
                    int px = p % w, py = p / w;
                    area++;
                    sumX += px;
                    sumY += py;
                    minX = Math.min(minX, px);
                    maxX = Math.max(maxX, px);
                    minY = Math.min(minY, py);
                    maxY = Math.max(maxY, py);
                    first = Math.min(first, p);
                }
            }
            int bw = maxX - minX + 1, bh = maxY - minY + 1;
            if ((minX <= 1 || maxX >= w - 2) && bw < 40) { // 이미지 좌우 가장자리에 걸친 가는 조각(페이지 여백·그라데이션 잔재)은 도형이 아니다
                continue;
            }
            // 돔 경기장의 작은 블록은 큰 흰 숫자가 픽셀을 반 넘게 차지하고(픽셀 수 150~300) 안쪽 띠는 높이가 11px 정도라, 경계 상자가 충분하면 작은 블록도 남긴다(기본 문턱에서만. 연한 블록용 낮은 문턱에서는 잡티가 늘어난다)
            boolean small = allowSmall && area >= SMALL_AREA && (long) bw * bh >= MIN_AREA && Math.min(bw, bh) >= SMALL_SIDE;
            if ((area < MIN_AREA && !small) || bw > w * 0.8 || area > (long) w * h * MAX_AREA_RATIO || (Math.min(bw, bh) < MIN_SIDE && !small)) {
                continue;
            }
            List<int[]> contour = trace(grp, gid, w, h, first);
            // 가장자리의 1픽셀 돌기에서 추적이 일찍 끝나 외곽선이 너무 작게 나오면 가장자리 픽셀들의 볼록 껍질로 대신한다
            if (contour.size() < 12 || Math.abs(shoelace(contour)) < 0.6 * area) {
                contour = boundaryHull(grp, gid, w, h, minX, maxX, minY, maxY);
            }
            if (contour.size() < 3) {
                continue;
            }
            List<int[]> shape = chooseShape(contour, area);
            if (shape == null) {
                continue;
            }
            List<int[]> poly = simplify(shape);
            if (poly.size() >= 3) {
                int rawTotal = Math.max(1, ms.stream().mapToInt(r -> raws.get(r - 1).pixels().length).sum());
                out.add(new Segment(0, poly, area, (int) (sumX / area), (int) (sumY / area), satSum / rawTotal, valSum / rawTotal));
            }
        }
        return out;
    }

    /**
     * 외곽선 모양을 고른다(pixelArea 는 도형 안의 실제 픽셀 수). 색 경계의 잡티로 들쭉날쭉한 외곽선을 다듬는다:
     * 볼록 껍질 넓이가 외곽선 넓이의 1.35배 이하(거의 볼록한 블록)이면 껍질, 껍질에 비해 속이 많이 비었어도(구멍·글자) 픽셀이 껍질의 45% 이상을
     * 채우고 외곽선 안이 75% 미만만 찼으면 껍질(블록은 볼록하다고 보고), 그보다 오목하지만 단단한 도형(무대 같은 것)은 매끄럽게 다듬은 외곽선을 쓴다.
     * 껍질의 25%도 못 채우는 가늘고 찢어진 조각은 도형이 아니라고 보고 null 이다.
     */
    static List<int[]> chooseShape(List<int[]> contour, int pixelArea) {
        List<int[]> hull = convexHull(contour);
        if (hull.size() < 3) {
            return null;
        }
        double ca = Math.abs(shoelace(contour)), ha = Math.abs(shoelace(hull));
        if (ca <= 0 || ha <= 0 || pixelArea < ha * 0.25) {
            return null;
        }
        if (pixelArea >= ha * 0.5) { // 좌석 블록은 대개 볼록하다: 껍질의 절반 이상을 채우면 껍질(들쭉날쭉한 외곽선·글자 자국을 무시)
            // 단 속이 꽉 찬(외곽선의 90% 이상) ㄱ자·ㄷ자 블록(화정체육관 N·A·S1·S2, 사용자 지시 2026-10-20)은 홈을 살려 외곽선을 쓴다(꼭짓점은 다듬기 단계에서 8개 이하로)
            if (ca <= ha * 0.9 && pixelArea >= ca * 0.9) {
                return contour;
            }
            return hull;
        }
        if (pixelArea < ca * 0.75) { // 오목하면서 속도 성긴 도형(점선·글자 조각이 이어 붙은 것)은 도형이 아니다
            return null;
        }
        return smooth(contour);
    }

    /**
     * 볼록하지 않아 껍질을 못 쓰는 외곽선(무대 같은 것)의 들쭉날쭉함을 줄인다: 일정 간격으로 다시 뽑은 점들에
     * Chaikin 모서리 깎기를 두 번 적용한다(닫힌 곡선, 원래 모양에서 크게 벗어나지 않는다).
     */
    static List<int[]> smooth(List<int[]> closed) {
        int n = closed.size();
        if (n < 12) {
            return closed;
        }
        int step = Math.max(1, n / 60);
        List<double[]> pts = new ArrayList<>();
        for (int i = 0; i < n; i += step) {
            pts.add(new double[]{closed.get(i)[0], closed.get(i)[1]});
        }
        for (int it = 0; it < 2; it++) {
            List<double[]> next = new ArrayList<>();
            for (int i = 0; i < pts.size(); i++) {
                double[] p = pts.get(i), q = pts.get((i + 1) % pts.size());
                next.add(new double[]{0.75 * p[0] + 0.25 * q[0], 0.75 * p[1] + 0.25 * q[1]});
                next.add(new double[]{0.25 * p[0] + 0.75 * q[0], 0.25 * p[1] + 0.75 * q[1]});
            }
            pts = next;
        }
        List<int[]> out = new ArrayList<>();
        for (double[] p : pts) {
            out.add(new int[]{(int) Math.round(p[0]), (int) Math.round(p[1])});
        }
        return out;
    }

    /** 꼭짓점 목록이 이루는 다각형의 부호 있는 넓이(다른 클래스에서 쓴다). */
    static double shoelaceArea(List<int[]> pts) {
        return shoelace(pts);
    }

    private static double shoelace(List<int[]> pts) {
        double a = 0;
        for (int i = 0; i < pts.size(); i++) {
            int[] p = pts.get(i), q = pts.get((i + 1) % pts.size());
            a += (double) p[0] * q[1] - (double) q[0] * p[1];
        }
        return a / 2;
    }

    /** Andrew 단조 체인 볼록 껍질. */
    static List<int[]> convexHull(List<int[]> in) {
        List<int[]> pts = new ArrayList<>(in);
        pts.sort(Comparator.<int[]>comparingInt(p -> p[0]).thenComparingInt(p -> p[1]));
        int n = pts.size();
        if (n < 3) {
            return pts;
        }
        int[][] h = new int[2 * n][];
        int k = 0;
        for (int i = 0; i < n; i++) {
            while (k >= 2 && cross(h[k - 2], h[k - 1], pts.get(i)) <= 0) {
                k--;
            }
            h[k++] = pts.get(i);
        }
        for (int i = n - 2, t = k + 1; i >= 0; i--) {
            while (k >= t && cross(h[k - 2], h[k - 1], pts.get(i)) <= 0) {
                k--;
            }
            h[k++] = pts.get(i);
        }
        return new ArrayList<>(Arrays.asList(h).subList(0, k - 1));
    }

    private static long cross(int[] o, int[] a, int[] b) {
        return (long) (a[0] - o[0]) * (b[1] - o[1]) - (long) (a[1] - o[1]) * (b[0] - o[0]);
    }

    /** 도형(grp==id)의 가장자리 픽셀(4방향 이웃 중 도형이 아닌 것이 있는 픽셀)들의 볼록 껍질. */
    private static List<int[]> boundaryHull(int[] grp, int id, int w, int h, int minX, int maxX, int minY, int maxY) {
        List<int[]> pts = new ArrayList<>();
        for (int y = minY; y <= maxY; y++) {
            for (int x = minX; x <= maxX; x++) {
                if (grp[y * w + x] != id) {
                    continue;
                }
                boolean edge = x == 0 || y == 0 || x == w - 1 || y == h - 1
                        || grp[y * w + x - 1] != id || grp[y * w + x + 1] != id || grp[(y - 1) * w + x] != id || grp[(y + 1) * w + x] != id;
                if (edge) {
                    pts.add(new int[]{x, y});
                }
            }
        }
        return convexHull(pts);
    }

    private static final int[] DX = {-1, -1, 0, 1, 1, 1, 0, -1};
    private static final int[] DY = {0, -1, -1, -1, 0, 1, 1, 1};

    /** Moore 이웃 추적으로 바깥 경계를 시계 방향으로 따라간다(start 는 래스터 순서 첫 픽셀 = 가장 위·왼쪽). */
    private static List<int[]> trace(int[] label, int id, int w, int h, int start) {
        int sx = start % w, sy = start / w;
        List<int[]> pts = new ArrayList<>();
        int cx = sx, cy = sy, dir = 0;
        pts.add(new int[]{cx, cy});
        int limit = w * h;
        for (int step = 0; step < limit; step++) {
            boolean moved = false;
            for (int i = 0; i < 8; i++) {
                int d = (dir + i) % 8;
                int nx = cx + DX[d], ny = cy + DY[d];
                if (nx >= 0 && nx < w && ny >= 0 && ny < h && label[ny * w + nx] == id) {
                    cx = nx;
                    cy = ny;
                    dir = (d + 6) % 8;
                    moved = true;
                    break;
                }
            }
            if (!moved || (cx == sx && cy == sy)) {
                break;
            }
            pts.add(new int[]{cx, cy});
        }
        return pts;
    }

    /** 꼭짓점이 40개 이하가 될 때까지 허용 오차를 키우며 RDP 로 줄인다. */
    static List<int[]> simplify(List<int[]> closed) {
        double eps = 2.5;
        List<int[]> out = rdpClosed(closed, eps);
        while (out.size() > MAX_VERTICES && eps < 200) {
            eps *= 1.4;
            out = rdpClosed(closed, eps);
        }
        return out;
    }

    private static List<int[]> rdpClosed(List<int[]> pts, double eps) {
        int n = pts.size();
        if (n < 4) {
            return pts;
        }
        int far = 0;
        long best = -1;
        int[] a = pts.get(0);
        for (int i = 1; i < n; i++) {
            long dx = pts.get(i)[0] - a[0], dy = pts.get(i)[1] - a[1];
            long d = dx * dx + dy * dy;
            if (d > best) {
                best = d;
                far = i;
            }
        }
        List<int[]> first = new ArrayList<>(pts.subList(0, far + 1));
        List<int[]> second = new ArrayList<>(pts.subList(far, n));
        second.add(pts.get(0));
        List<int[]> r1 = rdp(first, eps);
        List<int[]> r2 = rdp(second, eps);
        List<int[]> out = new ArrayList<>(r1);
        out.addAll(r2.subList(1, r2.size() - 1));
        return out;
    }

    private static List<int[]> rdp(List<int[]> pts, double eps) {
        int n = pts.size();
        if (n < 3) {
            return new ArrayList<>(pts);
        }
        int[] a = pts.get(0), b = pts.get(n - 1);
        double maxD = -1;
        int idx = -1;
        for (int i = 1; i < n - 1; i++) {
            double d = distToSegment(pts.get(i), a, b);
            if (d > maxD) {
                maxD = d;
                idx = i;
            }
        }
        if (maxD <= eps) {
            return new ArrayList<>(List.of(a, b));
        }
        List<int[]> left = rdp(pts.subList(0, idx + 1), eps);
        List<int[]> right = rdp(pts.subList(idx, n), eps);
        List<int[]> out = new ArrayList<>(left);
        out.addAll(right.subList(1, right.size()));
        return out;
    }

    private static double distToSegment(int[] p, int[] a, int[] b) {
        double dx = b[0] - a[0], dy = b[1] - a[1];
        double len2 = dx * dx + dy * dy;
        double t = len2 == 0 ? 0 : Math.max(0, Math.min(1, ((p[0] - a[0]) * dx + (p[1] - a[1]) * dy) / len2));
        double px = a[0] + t * dx, py = a[1] + t * dy;
        return Math.hypot(p[0] - px, p[1] - py);
    }

    private static Polygon toPolygon(List<int[]> pts) {
        Polygon p = new Polygon();
        for (int[] pt : pts) {
            p.addPoint(pt[0], pt[1]);
        }
        return p;
    }

    // ---- 번호 그리기 ----

    private static final String[] DIGITS = {
            "01110100011001110101110011000101110", // 0
            "00100011000010000100001000010001110", // 1
            "01110100010000100110010001000011111", // 2
            "11110000010000101110000010000111110", // 3
            "00010001100101010010111110001000010", // 4
            "11111100001111000001000011000101110", // 5
            "00110010001000011110100011000101110", // 6
            "11111000010001000100010000100001000", // 7
            "01110100011000101110100011000101110", // 8
            "01110100011000101111000010001001100"  // 9
    };

    /** 한 도형을 크게(변의 최대 size px) 잘라 JPEG 로 돌려준다. 이름이 의심스러운 도형만 다시 읽을 때 쓴다. */
    public static byte[] bigTile(byte[] jpeg, Segment s, int size) {
        try {
            BufferedImage src = ImageIO.read(new ByteArrayInputStream(jpeg));
            int minX = Integer.MAX_VALUE, maxX = 0, minY = Integer.MAX_VALUE, maxY = 0;
            for (int[] p : s.pixels()) {
                minX = Math.min(minX, p[0]);
                maxX = Math.max(maxX, p[0]);
                minY = Math.min(minY, p[1]);
                maxY = Math.max(maxY, p[1]);
            }
            int pad = Math.max(12, Math.min(maxX - minX, maxY - minY) / 3);
            int sx = Math.max(0, minX - pad), sy = Math.max(0, minY - pad);
            int sw = Math.min(src.getWidth() - sx, maxX - minX + 1 + 2 * pad), sh = Math.min(src.getHeight() - sy, maxY - minY + 1 + 2 * pad);
            double scale = Math.min((double) size / sw, (double) size / sh);
            int dw = Math.max(1, (int) (sw * scale)), dh = Math.max(1, (int) (sh * scale));
            BufferedImage out = new BufferedImage(dw, dh, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = out.createGraphics();
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            g.drawImage(src.getSubimage(sx, sy, sw, sh), 0, 0, dw, dh, null);
            g.dispose();
            return jpeg(out);
        } catch (IOException e) {
            throw new IllegalStateException("tile failed");
        }
    }

    private static final int TILE = 150;
    private static final int TILE_COLS = 8;

    /**
     * 도형마다 주변까지 잘라 키운 타일을 격자로 모은 이미지(왼쪽 위에 도형 번호). 지도에서 10px 남짓한 구역 이름 글자를
     * 모델이 읽기 쉽게 확대해 보여 주는 용도다(조각내서 보는 방식).
     */
    private static byte[] tileSheet(BufferedImage src, List<Segment> segments) {
        int n = segments.size();
        int rows = Math.max(1, (n + TILE_COLS - 1) / TILE_COLS);
        BufferedImage out = new BufferedImage(TILE_COLS * TILE, rows * TILE, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        g.setColor(new Color(40, 40, 40));
        g.fillRect(0, 0, out.getWidth(), out.getHeight());
        for (int i = 0; i < n; i++) {
            Segment s = segments.get(i);
            int minX = Integer.MAX_VALUE, maxX = 0, minY = Integer.MAX_VALUE, maxY = 0;
            for (int[] p : s.pixels()) {
                minX = Math.min(minX, p[0]);
                maxX = Math.max(maxX, p[0]);
                minY = Math.min(minY, p[1]);
                maxY = Math.max(maxY, p[1]);
            }
            int pad = Math.max(12, Math.min(maxX - minX, maxY - minY) / 3); // 가장자리에 걸친 번호 원(예: i-dle)이 잘리지 않게 넉넉히 둔다
            int sx = Math.max(0, minX - pad), sy = Math.max(0, minY - pad);
            int sw = Math.min(src.getWidth() - sx, maxX - minX + 1 + 2 * pad), sh = Math.min(src.getHeight() - sy, maxY - minY + 1 + 2 * pad);
            double scale = Math.min((TILE - 6.0) / sw, (TILE - 6.0) / sh);
            int dw = Math.max(1, (int) (sw * scale)), dh = Math.max(1, (int) (sh * scale));
            int tx = (i % TILE_COLS) * TILE + (TILE - dw) / 2, ty = (i / TILE_COLS) * TILE + (TILE - dh) / 2;
            g.drawImage(src.getSubimage(sx, sy, sw, sh), tx, ty, dw, dh, null);
            g.setColor(new Color(90, 90, 90));
            g.drawRect((i % TILE_COLS) * TILE, (i / TILE_COLS) * TILE, TILE - 1, TILE - 1);
            drawLabel(g, String.valueOf(s.id()), (i % TILE_COLS) * TILE + 16, (i / TILE_COLS) * TILE + 12, out.getWidth(), out.getHeight());
        }
        g.dispose();
        return jpeg(out);
    }

    private static byte[] jpeg(BufferedImage out) {
        try {
            ImageWriter writer = ImageIO.getImageWritersByFormatName("jpeg").next();
            ImageWriteParam param = writer.getDefaultWriteParam();
            param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            param.setCompressionQuality(0.9f);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            try (MemoryCacheImageOutputStream ios = new MemoryCacheImageOutputStream(bos)) {
                writer.setOutput(ios);
                writer.write(null, new IIOImage(out, null, null), param);
            } finally {
                writer.dispose();
            }
            return bos.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException("encode failed");
        }
    }

    private static byte[] annotate(BufferedImage src, List<Segment> segments) {
        BufferedImage out = new BufferedImage(src.getWidth(), src.getHeight(), BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.drawImage(src, 0, 0, null);
        g.setStroke(new BasicStroke(1.5f));
        for (Segment s : segments) {
            g.setColor(new Color(0, 200, 0));
            g.drawPolygon(toPolygon(s.pixels()));
        }
        for (Segment s : segments) {
            int[] at = labelSpot(s, src, String.valueOf(s.id()).length());
            drawLabel(g, String.valueOf(s.id()), at[0], at[1], src.getWidth(), src.getHeight());
        }
        g.dispose();
        try {
            ImageWriter writer = ImageIO.getImageWritersByFormatName("jpeg").next();
            ImageWriteParam param = writer.getDefaultWriteParam();
            param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            param.setCompressionQuality(0.9f);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            try (MemoryCacheImageOutputStream ios = new MemoryCacheImageOutputStream(bos)) {
                writer.setOutput(ios);
                writer.write(null, new IIOImage(out, null, null), param);
            } finally {
                writer.dispose();
            }
            return bos.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException("annotate encode failed");
        }
    }

    /** 번호 상자 위치: 이름 글자가 놓이는 도형 가운데를 피해 도형 위쪽 가장자리 안쪽(가운데 x, 맨 위에서 11px 아래)에 두고, 도형 밖이면 무게중심으로 되돌린다. */
    /**
     * 번호표 자리: 도형 안의 몇 후보(위쪽 가운데·중심·좌우 1/4·아래쪽 가운데) 중 번호표 상자 안에 밝은 글자 픽셀(휘도 180 이상·채도 0.35 미만)이 가장 적은 곳.
     * 얇은 블록(고척돔 300번대)에서 번호표가 지도에 인쇄된 구역 번호를 덮어 AI가 못 읽는 것을 막는다. 같으면 앞 후보(위쪽 가운데)를 쓴다.
     */
    private static int[] labelSpot(Segment s, BufferedImage src, int digits) {
        int minY = Integer.MAX_VALUE, maxY = 0, minX = Integer.MAX_VALUE, maxX = 0;
        for (int[] p : s.pixels()) {
            minY = Math.min(minY, p[1]);
            maxY = Math.max(maxY, p[1]);
            minX = Math.min(minX, p[0]);
            maxX = Math.max(maxX, p[0]);
        }
        Polygon poly = toPolygon(s.pixels());
        int midY = (minY + maxY) / 2;
        int[][] cands = {{s.cx(), minY + 11}, {s.cx(), s.cy()}, {(minX * 3 + maxX) / 4, midY}, {(minX + maxX * 3) / 4, midY}, {s.cx(), maxY - 11}};
        int halfW = (digits * 12) / 2 + 2, halfH = 9;
        int[] best = null;
        int bestText = Integer.MAX_VALUE;
        for (int[] c : cands) {
            if (!poly.contains(c[0], c[1])) {
                continue;
            }
            int text = 0;
            for (int y = Math.max(0, c[1] - halfH); y < Math.min(src.getHeight(), c[1] + halfH); y++) {
                for (int x = Math.max(0, c[0] - halfW); x < Math.min(src.getWidth(), c[0] + halfW); x++) {
                    int px = src.getRGB(x, y), r = (px >> 16) & 255, gg = (px >> 8) & 255, b = px & 255;
                    int mx = Math.max(r, Math.max(gg, b)), mn = Math.min(r, Math.min(gg, b));
                    if (0.30 * r + 0.59 * gg + 0.11 * b >= 180 && mx > 0 && (double) (mx - mn) / mx < 0.35) {
                        text++;
                    }
                }
            }
            if (text < bestText) {
                bestText = text;
                best = c;
            }
        }
        return best != null ? best : new int[]{s.cx(), s.cy()};
    }

    private static void drawLabel(Graphics2D g, String text, int cx, int cy, int w, int h) {
        int scale = 2, cw = 5 * scale, ch = 7 * scale, gap = scale;
        int tw = text.length() * cw + (text.length() - 1) * gap;
        int x0 = Math.max(1, Math.min(w - tw - 3, cx - tw / 2));
        int y0 = Math.max(1, Math.min(h - ch - 3, cy - ch / 2));
        g.setColor(new Color(255, 255, 255, 235));
        g.fillRect(x0 - 2, y0 - 2, tw + 4, ch + 4);
        g.setColor(Color.RED);
        g.drawRect(x0 - 2, y0 - 2, tw + 3, ch + 3);
        g.setColor(Color.BLACK);
        int x = x0;
        for (char c : text.toCharArray()) {
            String bits = DIGITS[c - '0'];
            for (int i = 0; i < 35; i++) {
                if (bits.charAt(i) == '1') {
                    g.fillRect(x + (i % 5) * scale, y0 + (i / 5) * scale, scale, scale);
                }
            }
            x += cw + gap;
        }
    }
}
