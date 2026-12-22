import { newZoneRowId, type ZoneRow } from "./zones";

// 관리자 구역 직접 그리기 — 화면과 분리한 순수 함수.
// 도형(piece)은 0~1000 정수 좌표(가로·세로 각각 정규화)이고, 서버 PerformanceZoneSanitizer 와 같은 한도를 지킨다.

export const PIECES_MAX = 8;
export const VERTICES_MAX = 40;
const AREA_MIN = 30; // 실수로 눌러 생긴 점 같은 도형을 거른다(1000×1000 기준)

export type Pt = [number, number];
export type DrawPiece = { id: number; zoneId: number | null; pts: Pt[] };
export type DrawZone = { id: number; name: string; /** 이 창에서 새로 만든 구역 */ fresh: boolean };
export type DrawDoc = { zones: DrawZone[]; pieces: DrawPiece[] };

const clamp = (n: number) => Math.min(1000, Math.max(0, Math.round(n)));
export const toPt = (x: number, y: number): Pt => [clamp(x), clamp(y)];

/** 서버와 같은 기준으로 같은 구역인지 비교하는 키 (전각·공백·대소문자 무시) */
export const nameKey = (s: string) => s.normalize("NFKC").replace(/[\s\u00a0\ufeff]+/g, "").toUpperCase();

export function toDoc(rows: ZoneRow[]): DrawDoc {
  const pieces: DrawPiece[] = [];
  for (const r of rows) {
    for (const p of r.shapePolygons ?? []) {
      if (p.length >= 3) pieces.push({ id: newZoneRowId(), zoneId: r.id, pts: p.map((v) => toPt(v[0], v[1])) });
    }
  }
  return { zones: rows.map((r) => ({ id: r.id, name: r.name, fresh: false })), pieces };
}

export function toRows(doc: DrawDoc): ZoneRow[] {
  return doc.zones.map((z) => {
    const own = doc.pieces.filter((p) => p.zoneId === z.id).map((p) => p.pts as number[][]);
    return { id: z.id, name: z.name, shapePolygons: own.length > 0 ? own : null };
  });
}

/** 이 창에서 만들었는데 도형이 하나도 없는 구역은 이름을 잘못 적은 흔적이라 뺀다(원래 있던 이름은 남긴다) */
export function prune(doc: DrawDoc): DrawDoc {
  return { ...doc, zones: doc.zones.filter((z) => !z.fresh || doc.pieces.some((p) => p.zoneId === z.id)) };
}

export function areaOf(pts: Pt[]): number {
  let s = 0;
  pts.forEach(([x, y], i) => {
    const [nx, ny] = pts[(i + 1) % pts.length];
    s += x * ny - nx * y;
  });
  return Math.abs(s) / 2;
}

/** 이어서 같은 자리에 찍힌 점을 빼고, 도형이 될 수 없으면 null */
export function finishPolygon(raw: Pt[]): Pt[] | null {
  const pts = raw.filter((p, i) => i === 0 || p[0] !== raw[i - 1][0] || p[1] !== raw[i - 1][1]);
  while (pts.length > 1 && pts[0][0] === pts[pts.length - 1][0] && pts[0][1] === pts[pts.length - 1][1]) pts.pop();
  if (pts.length < 3 || pts.length > VERTICES_MAX || areaOf(pts) < AREA_MIN) return null;
  return pts;
}

export const rectPolygon = (a: Pt, b: Pt): Pt[] | null =>
  finishPolygon([
    [Math.min(a[0], b[0]), Math.min(a[1], b[1])],
    [Math.max(a[0], b[0]), Math.min(a[1], b[1])],
    [Math.max(a[0], b[0]), Math.max(a[1], b[1])],
    [Math.min(a[0], b[0]), Math.max(a[1], b[1])],
  ]);

/** 도형을 지도 밖으로 나가지 않는 만큼만 옮긴다(모양 유지) */
export function movePolygon(pts: Pt[], dx: number, dy: number): Pt[] {
  const xs = pts.map((p) => p[0]);
  const ys = pts.map((p) => p[1]);
  const mx = Math.round(Math.min(1000 - Math.max(...xs), Math.max(-Math.min(...xs), dx)));
  const my = Math.round(Math.min(1000 - Math.max(...ys), Math.max(-Math.min(...ys), dy)));
  return pts.map(([x, y]) => [x + mx, y + my]);
}

/** 도형에 구역 이름을 붙인다. 같은 이름의 구역이 있으면 그 구역의 조각이 되고 없으면 새 구역을 만든다 */
export function assignName(doc: DrawDoc, pieceId: number, name: string): { doc: DrawDoc } | { error: string } {
  const t = name.trim();
  if (!t) return { error: "구역 이름을 입력해 주세요." };
  if (t.length > 30) return { error: "구역 이름은 30자 이하로 입력해 주세요." };
  const same = doc.zones.find((z) => nameKey(z.name) === nameKey(t));
  if (same && doc.pieces.filter((p) => p.zoneId === same.id && p.id !== pieceId).length >= PIECES_MAX) {
    return { error: `한 구역에는 도형을 ${PIECES_MAX}개까지 그릴 수 있어요.` };
  }
  if (!same && doc.zones.length >= 1000) return { error: "구역은 1,000개까지 만들 수 있어요." };
  const zone = same ?? { id: newZoneRowId(), name: t, fresh: true };
  return {
    doc: prune({
      zones: same ? doc.zones : [...doc.zones, zone],
      pieces: doc.pieces.map((p) => (p.id === pieceId ? { ...p, zoneId: zone.id } : p)),
    }),
  };
}
