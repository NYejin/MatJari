import { useCallback, useEffect, useMemo, useRef, useState, type PointerEvent } from "react";
import { createPortal } from "react-dom";
import { labelAnchor, newZoneRowId, previewHeight, type ZoneRow } from "../api/zones";
import {
  VERTICES_MAX,
  assignName,
  finishPolygon,
  movePolygon,
  prune,
  rectPolygon,
  toDoc,
  toPt,
  toRows,
  type DrawDoc,
  type Pt,
} from "../api/zoneDraw";
import { FULL_VIEW, clampView, clientToSvg, panBy, zoomAt, type ZoomView } from "../api/zoomMath";
import type { SeatmapImage } from "../types/performance";
import { button, input, ui } from "./adminUi";
import { originalLayer, useOriginal } from "./ZoneMap";

// 관리자 구역 직접 그리기(전체 화면). 좌석표를 깔고 도형을 그린 뒤 이름을 붙인다.
// [그리기 완료]를 누르면 구역 카드의 편집 목록만 바뀌고, 저장은 기존처럼 사유 + 구역 저장으로 한다.
// PC에서 고른 배경 이미지는 브라우저 안에서만 쓰고 서버로 보내지 않는다.

export type LocalBackground = { url: string; aspect: number };

interface Props {
  rows: ZoneRow[];
  aspect: number | null;
  seatmapImage: SeatmapImage | null;
  background: LocalBackground | null;
  onClose: () => void;
  onApply: (r: { rows: ZoneRow[]; aspect: number | null; background: LocalBackground | null }) => void;
}

type Tool = "polygon" | "rect" | "edit";
type Drag =
  | { kind: "pan"; x: number; y: number; moved: boolean; tap?: Pt }
  | { kind: "rect"; from: Pt; to: Pt }
  | { kind: "vertex"; pieceId: number; index: number; before: DrawDoc; moved: boolean }
  | { kind: "move"; pieceId: number; from: Pt; pts: Pt[]; before: DrawDoc; moved: boolean };

const TOOLS: { id: Tool; label: string; help: string }[] = [
  { id: "polygon", label: "점 찍어 그리기", help: "모서리를 차례로 누르고, 첫 점을 다시 누르거나 Enter로 끝내요. Backspace는 마지막 점 취소, Esc는 그리던 도형 취소예요." },
  { id: "rect", label: "사각형", help: "한쪽 모서리에서 반대쪽 모서리까지 끌면 사각형이 돼요." },
  { id: "edit", label: "고치기", help: "도형을 눌러 고르고 끌어서 옮겨요. 보라색 점은 모서리 이동, 작은 흰 점은 모서리 추가, 점을 두 번 누르면 그 모서리를 지워요. Delete는 도형 삭제예요." },
];
const SLOP = 5;
/** 화면이 그대로 보여 줄 수 있는 비율(previewHeight 의 제한과 같다) */
const ASPECT_MIN = 1 / 3;
const ASPECT_MAX = 4;

export default function ZoneDrawDialog({ rows, aspect: aspect0, seatmapImage, background, onClose, onApply }: Props) {
  const initial = useMemo(() => toDoc(rows), []); // eslint-disable-line react-hooks/exhaustive-deps
  const [doc, setDoc] = useState<DrawDoc>(initial);
  const [history, setHistory] = useState<DrawDoc[]>([]);
  const [tool, setTool] = useState<Tool>("polygon");
  const [draft, setDraft] = useState<Pt[]>([]);
  const [hover, setHover] = useState<Pt | null>(null);
  const [selected, setSelected] = useState<number | null>(null);
  const [name, setName] = useState("");
  const [nameError, setNameError] = useState("");
  const [message, setMessage] = useState("");
  const [local, setLocal] = useState<LocalBackground | null>(background);
  const [confirmClose, setConfirmClose] = useState(false);
  const [view, setView] = useState<ZoomView>(FULL_VIEW);
  const [box, setBox] = useState({ w: 1, h: 1 });
  const [rect, setRect] = useState<{ from: Pt; to: Pt } | null>(null);

  const dialogRef = useRef<HTMLDialogElement>(null);
  const canvasRef = useRef<HTMLDivElement>(null);
  const nameRef = useRef<HTMLInputElement>(null);
  const fileRef = useRef<HTMLInputElement>(null);
  const drag = useRef<Drag | null>(null);
  const lastVertexTap = useRef<{ key: string; t: number } | null>(null);

  const aspect = local ? local.aspect : aspect0;
  const orig = useOriginal(local ? null : seatmapImage);
  const H = previewHeight(aspect);
  const sy = H / 1000;
  const canDraw = !!local || !!seatmapImage || doc.pieces.length > 0;
  const ppu = clientToSvg(0, 0, box.w, box.h, view, 1000, H).pxPerUnit;
  const unit = 1 / ppu; // 화면 1px 에 해당하는 SVG 길이
  const zoneName = (id: number | null) => doc.zones.find((z) => z.id === id)?.name.trim() ?? "";
  const selectedPiece = doc.pieces.find((p) => p.id === selected) ?? null;
  const unnamed = doc.pieces.filter((p) => p.zoneId === null);
  const shapeless = doc.zones.filter((z) => !doc.pieces.some((p) => p.zoneId === z.id));
  const dirty = doc !== initial || draft.length > 0 || local !== background;

  useEffect(() => {
    const d = dialogRef.current;
    if (d && !d.open) d.showModal();
    canvasRef.current?.focus();
    const overflow = document.body.style.overflow;
    document.body.style.overflow = "hidden";
    return () => {
      document.body.style.overflow = overflow;
    };
  }, []);

  useEffect(() => {
    const el = canvasRef.current;
    if (!el) return;
    const ro = new ResizeObserver(() => setBox({ w: Math.max(1, el.clientWidth), h: Math.max(1, el.clientHeight) }));
    ro.observe(el);
    return () => ro.disconnect();
  }, []);

  useEffect(() => setView(FULL_VIEW), [H]);

  // 이름이 필요한 도형이 골라지면 이름 칸으로, 그 밖에 누른 버튼이 사라져 포커스를 잃었으면 그리기 영역으로 보낸다(단축키 유지)
  const needsName = selectedPiece !== null && selectedPiece.zoneId === null;
  useEffect(() => {
    if (needsName) nameRef.current?.focus();
    else if (!dialogRef.current?.contains(document.activeElement) || document.activeElement === dialogRef.current) canvasRef.current?.focus();
  }, [selected, needsName, doc]);

  // 휠은 확대·축소(전체 화면이라 페이지 스크롤과 겹치지 않는다)
  useEffect(() => {
    const el = canvasRef.current;
    if (!el) return;
    const onWheel = (e: WheelEvent) => {
      e.preventDefault();
      const r = el.getBoundingClientRect();
      setView((v) => {
        const a = clientToSvg(e.clientX - r.left, e.clientY - r.top, r.width, r.height, v, 1000, H);
        return zoomAt(v, v.scale * Math.exp(-e.deltaY * 0.0015), a.x, a.y, 1000, H);
      });
    };
    el.addEventListener("wheel", onWheel, { passive: false });
    return () => el.removeEventListener("wheel", onWheel);
  }, [H]);

  const commit = (next: DrawDoc, before: DrawDoc = doc) => {
    setHistory((h) => [...h.slice(-99), before]);
    setDoc(next);
    setConfirmClose(false);
  };

  const select = (id: number | null, d: DrawDoc = doc) => {
    setSelected(id);
    setNameError("");
    const p = d.pieces.find((x) => x.id === id);
    setName(p ? (d.zones.find((z) => z.id === p.zoneId)?.name.trim() ?? "") : "");
  };

  const at = (e: { clientX: number; clientY: number }): Pt => {
    const r = canvasRef.current!.getBoundingClientRect();
    const p = clientToSvg(e.clientX - r.left, e.clientY - r.top, r.width, r.height, view, 1000, H);
    return toPt(p.x, p.y / sy);
  };
  /** 두 점 사이 화면 거리(px) */
  const px = (a: Pt, b: Pt) => Math.hypot(a[0] - b[0], (a[1] - b[1]) * sy) * ppu;

  const addPiece = (pts: Pt[] | null) => {
    setDraft([]);
    setHover(null);
    if (!pts) {
      setMessage("도형이 너무 작거나 점이 부족해서 만들지 않았어요.");
      return;
    }
    const piece = { id: newZoneRowId(), zoneId: null, pts };
    const next = { ...doc, pieces: [...doc.pieces, piece] };
    commit(next);
    select(piece.id, next);
    setMessage("도형을 그렸어요. 구역 이름을 적고 Enter를 누르세요.");
  };

  const tapPolygon = (p: Pt) => {
    if (draft.length >= 3 && (px(p, draft[0]) <= 10 || px(p, draft[draft.length - 1]) <= 4)) return addPiece(finishPolygon(draft));
    if (draft.length > 0 && px(p, draft[draft.length - 1]) <= 4) return;
    if (draft.length >= VERTICES_MAX) return setMessage(`한 도형의 점은 ${VERTICES_MAX}개까지예요. 첫 점을 눌러 끝내세요.`);
    if (draft.length === 0) select(null);
    setMessage("");
    setDraft([...draft, p]);
  };

  const undo = () => {
    if (draft.length > 0) return setDraft(draft.slice(0, -1));
    const prev = history[history.length - 1];
    if (!prev) return;
    setHistory(history.slice(0, -1));
    setDoc(prev);
    select(prev.pieces.some((p) => p.id === selected) ? selected : null, prev);
  };

  const removeSelected = () => {
    if (!selectedPiece) return;
    commit(prune({ ...doc, pieces: doc.pieces.filter((p) => p.id !== selectedPiece.id) }));
    select(null);
    setMessage("도형을 지웠어요. 되돌리려면 [되돌리기]를 누르세요.");
  };

  const giveName = (value: string) => {
    if (!selectedPiece) return;
    const r = assignName(doc, selectedPiece.id, value);
    if ("error" in r) return setNameError(r.error);
    commit(r.doc);
    // 이름이 빠진 다른 도형이 있으면 이어서 이름을 받는다
    const rest = r.doc.pieces.find((p) => p.zoneId === null);
    select(rest?.id ?? null, r.doc);
    setMessage(`${value.trim()} 구역에 도형을 붙였어요.`);
    if (!rest) canvasRef.current?.focus();
  };

  const requestClose = () => {
    if (!dirty) return onClose();
    setConfirmClose(true);
  };

  const pickFile = (file: File | undefined) => {
    if (!file) return;
    if (!file.type.startsWith("image/") || file.type === "image/svg+xml") return setMessage("JPEG·PNG 같은 사진 파일을 골라 주세요.");
    const url = URL.createObjectURL(file);
    const img = new Image();
    const reject = (text: string) => {
      URL.revokeObjectURL(url);
      setMessage(text);
    };
    img.onerror = () => reject("이미지를 열지 못했어요.");
    img.onload = () => {
      const a = img.naturalWidth / img.naturalHeight;
      if (!(a >= ASPECT_MIN && a <= ASPECT_MAX)) return reject("이미지가 너무 길쭉해요. 좌석표 부분만 잘라서 골라 주세요.");
      setLocal({ url, aspect: Math.round(a * 1000) / 1000 });
      setDraft([]);
      setMessage(
        doc.pieces.length > 0
          ? "배경을 바꿨어요. 이미 있는 도형은 새 이미지와 위치가 다를 수 있으니 확인하거나 [도형 모두 지우기]를 누르세요."
          : "좌석표를 깔았어요. 구역 모서리를 따라 그려 주세요."
      );
      canvasRef.current?.focus();
    };
    img.src = url;
  };

  const onPointerDown = (e: PointerEvent<HTMLDivElement>) => {
    if (drag.current || !canDraw || (e.button !== 0 && e.button !== 1)) return;
    e.preventDefault(); // 이미지 끌기·가운데 버튼 자동 스크롤 방지
    e.currentTarget.focus();
    try {
      e.currentTarget.setPointerCapture(e.pointerId);
    } catch {
      /* 이미 끝난 포인터 */
    }
    const p = at(e);
    const t = e.target as Element;
    if (e.button === 0 && tool === "rect") {
      select(null);
      drag.current = { kind: "rect", from: p, to: p };
      setRect({ from: p, to: p });
      return;
    }
    if (e.button === 0 && tool === "edit") {
      const vertex = t.getAttribute("data-vertex");
      const mid = t.getAttribute("data-mid");
      if (selectedPiece && vertex !== null) {
        drag.current = { kind: "vertex", pieceId: selectedPiece.id, index: Number(vertex), before: doc, moved: false };
        return;
      }
      if (selectedPiece && mid !== null) {
        const pts = [...selectedPiece.pts];
        pts.splice(Number(mid) + 1, 0, p);
        setDoc({ ...doc, pieces: doc.pieces.map((x) => (x.id === selectedPiece.id ? { ...x, pts } : x)) });
        drag.current = { kind: "vertex", pieceId: selectedPiece.id, index: Number(mid) + 1, before: doc, moved: true };
        return;
      }
      const piece = doc.pieces.find((x) => x.id === Number(t.getAttribute("data-piece")));
      if (piece) {
        if (piece.id !== selected) select(piece.id);
        drag.current = { kind: "move", pieceId: piece.id, from: p, pts: piece.pts, before: doc, moved: false };
        return;
      }
    }
    drag.current = { kind: "pan", x: e.clientX, y: e.clientY, moved: false, tap: e.button === 0 ? p : undefined };
  };

  const setPiece = (id: number, pts: Pt[]) => setDoc((d) => ({ ...d, pieces: d.pieces.map((x) => (x.id === id ? { ...x, pts } : x)) }));

  const onPointerMove = (e: PointerEvent<HTMLDivElement>) => {
    const d = drag.current;
    const p = at(e);
    if (!d) {
      if (tool === "polygon" && draft.length > 0) setHover(p);
      return;
    }
    if (d.kind === "pan") {
      if (!d.moved && Math.hypot(e.clientX - d.x, e.clientY - d.y) <= SLOP) return;
      d.moved = true;
      const dx = e.clientX - d.x;
      const dy = e.clientY - d.y;
      setView((v) => panBy(v, dx, dy, ppu, 1000, H));
      d.x = e.clientX;
      d.y = e.clientY;
    } else if (d.kind === "rect") {
      d.to = p;
      setRect({ from: d.from, to: p });
    } else if (d.kind === "vertex") {
      const cur = doc.pieces.find((x) => x.id === d.pieceId);
      if (!cur || (!d.moved && px(cur.pts[d.index], p) <= SLOP)) return;
      d.moved = true;
      setPiece(d.pieceId, cur.pts.map((v, i) => (i === d.index ? p : v)));
    } else {
      if (!d.moved && px(d.from, p) <= SLOP) return;
      d.moved = true;
      setPiece(d.pieceId, movePolygon(d.pts, p[0] - d.from[0], p[1] - d.from[1]));
    }
  };

  const onPointerUp = (e: PointerEvent<HTMLDivElement>, canceled: boolean) => {
    const d = drag.current;
    drag.current = null;
    if (!d) return;
    if (d.kind === "rect") {
      setRect(null);
      if (!canceled && px(d.from, d.to) > SLOP) addPiece(rectPolygon(d.from, d.to));
      return;
    }
    if (d.kind === "pan") {
      if (canceled || d.moved || !d.tap) return;
      if (tool === "polygon") tapPolygon(d.tap);
      else select(null);
      return;
    }
    if (canceled) {
      setDoc(d.before);
      return;
    }
    if (d.moved) {
      const pts = finishPolygon(doc.pieces.find((x) => x.id === d.pieceId)?.pts ?? []);
      if (!pts) {
        setDoc(d.before);
        setMessage("도형이 너무 작아져서 되돌렸어요.");
        return;
      }
      commit({ ...doc, pieces: doc.pieces.map((x) => (x.id === d.pieceId ? { ...x, pts } : x)) }, d.before);
      return;
    }
    if (d.kind === "vertex") {
      const key = `${d.pieceId}:${d.index}`;
      const last = lastVertexTap.current;
      if (last && last.key === key && e.timeStamp - last.t < 400) {
        lastVertexTap.current = null;
        const piece = doc.pieces.find((x) => x.id === d.pieceId);
        const pts = piece ? finishPolygon(piece.pts.filter((_, i) => i !== d.index)) : null;
        if (pts) commit({ ...doc, pieces: doc.pieces.map((x) => (x.id === d.pieceId ? { ...x, pts } : x)) });
        else setMessage("모서리는 3개 이상이어야 해요.");
      } else lastVertexTap.current = { key, t: e.timeStamp };
    }
  };

  /** Esc: 그리던 도형 취소 → 닫기 확인 취소 → 닫기 요청 순서 */
  const escape = () => {
    if (drag.current) return;
    if (draft.length > 0) {
      setDraft([]);
      setHover(null);
    } else if (confirmClose) setConfirmClose(false);
    else requestClose();
  };

  // 단축키는 글자 입력 칸 밖에서만
  const onKeyDown = (e: React.KeyboardEvent) => {
    e.stopPropagation(); // 바깥 관리자 폼으로 전달하지 않는다
    if (e.key === "Escape") {
      e.preventDefault(); // 연달아 누르면 브라우저가 cancel 을 막지 못하고 창을 닫아 그린 내용이 사라진다
      if (!e.nativeEvent.isComposing) escape();
      return;
    }
    const el = e.target as HTMLElement;
    if (el.tagName === "INPUT" || drag.current) return;
    if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === "z") {
      e.preventDefault();
      undo();
      return;
    }
    if (el.tagName === "BUTTON" && e.key === "Enter") return;
    if (e.key === "Enter" && draft.length > 0) {
      e.preventDefault();
      if (draft.length >= 3) addPiece(finishPolygon(draft));
    } else if (e.key === "Backspace" && draft.length > 0) {
      e.preventDefault();
      undo();
    } else if (e.key === "Delete" && selectedPiece) {
      e.preventDefault();
      removeSelected();
    }
  };

  const changeTool = (t: Tool) => {
    setTool(t);
    setDraft([]);
    setHover(null);
    if (t !== "edit" && selectedPiece?.zoneId != null) select(null);
    canvasRef.current?.focus();
  };

  const apply = () => {
    if (draft.length > 0) return setMessage("그리던 도형이 있어요. 첫 점을 눌러 끝내거나 Esc로 취소해 주세요.");
    if (unnamed.length > 0) {
      select(unnamed[0].id);
      setNameError("이 도형의 구역 이름을 적어 주세요.");
      nameRef.current?.focus();
      return;
    }
    onApply({ rows: toRows(doc), aspect, background: local });
  };

  const zoomBy = (f: number) => setView((v) => zoomAt(v, v.scale * f, v.x + 500 / v.scale, v.y + H / v.scale / 2, 1000, H));
  const points = (pts: Pt[]) => pts.map(([x, y]) => `${x},${y * sy}`).join(" ");
  const shaped = doc.zones.length - shapeless.length;

  return createPortal(
    <dialog
      ref={dialogRef}
      aria-labelledby="zone-draw-title"
      className="m-0 h-dvh max-h-none w-screen max-w-none border-0 bg-white p-0 text-gray-900"
      onKeyDown={onKeyDown}
      onCancel={(e) => {
        if (e.target !== e.currentTarget) return; // 파일 고르기 창 취소
        e.preventDefault();
        escape();
      }}
      onClose={(e) => {
        if (e.target !== e.currentTarget) return;
        // 브라우저가 강제로 닫았는데 그린 내용이 있으면 다시 열고 확인을 받는다
        if (dirty) {
          dialogRef.current?.showModal();
          setConfirmClose(true);
        } else onClose();
      }}
    >
      <div className="flex h-full min-h-0 flex-col">
        <header className="flex flex-wrap items-center gap-2 border-b border-gray-200 px-3 py-2">
          <h2 id="zone-draw-title" className={ui.sectionTitle}>
            구역 직접 그리기
          </h2>
          <div className="flex gap-1" role="group" aria-label="그리기 도구">
            {TOOLS.map((t) => (
              <button key={t.id} type="button" className={tool === t.id ? button.solid : button.outline} aria-pressed={tool === t.id} onClick={() => changeTool(t.id)}>
                {t.label}
              </button>
            ))}
          </div>
          <button type="button" className={button.outline} onClick={undo} disabled={draft.length === 0 && history.length === 0}>
            되돌리기
          </button>
          <div className="flex items-center gap-1" role="group" aria-label="확대·축소">
            <button type="button" className={button.outline} onClick={() => zoomBy(1 / 1.25)} aria-label="축소">
              −
            </button>
            <span className={`${ui.body} min-w-10 text-center tabular-nums`}>{Math.round(view.scale * 100)}%</span>
            <button type="button" className={button.outline} onClick={() => zoomBy(1.25)} aria-label="확대">
              +
            </button>
            <button type="button" className={button.outline} onClick={() => setView(FULL_VIEW)}>
              맞춤
            </button>
          </div>
          <input
            ref={fileRef}
            type="file"
            accept="image/*"
            className="sr-only"
            tabIndex={-1}
            aria-hidden="true"
            onChange={(e) => {
              pickFile(e.target.files?.[0]);
              e.target.value = "";
            }}
          />
          <button type="button" className={button.outline} onClick={() => fileRef.current?.click()}>
            {canDraw ? "배경 이미지 바꾸기" : "좌석표 이미지 고르기"}
          </button>
          <div className="ml-auto flex items-center gap-2">
            {confirmClose ? (
              <>
                <span className={ui.body} role="alert">
                  그린 내용이 사라져요.
                </span>
                <button type="button" className={button.danger} onClick={onClose}>
                  버리고 닫기
                </button>
                <button type="button" className={button.outline} onClick={() => setConfirmClose(false)}>
                  계속 그리기
                </button>
              </>
            ) : (
              <>
                <button type="button" className={button.outline} onClick={requestClose}>
                  취소
                </button>
                <button type="button" className={button.solid} onClick={apply}>
                  그리기 완료
                </button>
              </>
            )}
          </div>
        </header>

        <div className="flex min-h-0 flex-1 flex-col md:flex-row">
          <div className="relative min-h-0 min-w-0 flex-1 bg-gray-100">
            <div
              ref={canvasRef}
              tabIndex={0}
              role="group"
              aria-label="좌석표 그리기 영역"
              className="absolute inset-0 touch-none overflow-hidden outline-hidden select-none"
              style={{ cursor: !canDraw ? undefined : tool === "edit" ? "default" : "crosshair" }}
              onPointerDown={onPointerDown}
              onPointerMove={onPointerMove}
              onPointerUp={(e) => onPointerUp(e, false)}
              onPointerCancel={(e) => onPointerUp(e, true)}
              onPointerLeave={() => setHover(null)}
            >
              <svg viewBox={`${view.x} ${view.y} ${1000 / view.scale} ${H / view.scale}`} className="block size-full" preserveAspectRatio="xMidYMid meet">
                <rect x={0} y={0} width={1000} height={H} className="fill-white" />
                {local ? (
                  <image href={local.url} x={0} y={0} width={1000} height={H} preserveAspectRatio="none" />
                ) : (
                  originalLayer(seatmapImage, orig, H)
                )}
                {doc.pieces.map((p) => {
                  const on = p.id === selected;
                  return (
                    <polygon
                      key={p.id}
                      data-piece={p.id}
                      points={points(p.pts)}
                      strokeLinejoin="round"
                      vectorEffect="non-scaling-stroke"
                      strokeWidth={on ? 3 : 1.5}
                      fillOpacity={on ? 0.45 : 0.25}
                      className={p.zoneId === null ? "fill-red-500 stroke-red-600" : on ? "fill-accent-500 stroke-gray-900" : "fill-primary-500 stroke-primary-700"}
                    />
                  );
                })}
                {doc.pieces.map((p) => {
                  const a = labelAnchor([p.pts], sy);
                  if (!a || p.zoneId === null) return null;
                  return (
                    <text
                      key={`t-${p.id}`}
                      x={a.x}
                      y={a.y}
                      textAnchor="middle"
                      dominantBaseline="central"
                      fontSize={12 * unit}
                      fontWeight={700}
                      stroke="#fff"
                      strokeWidth={3 * unit}
                      paintOrder="stroke"
                      className="pointer-events-none fill-gray-900"
                    >
                      {zoneName(p.zoneId)}
                    </text>
                  );
                })}
                {tool === "edit" && selectedPiece && (
                  <>
                    {selectedPiece.pts.length < VERTICES_MAX &&
                      selectedPiece.pts.map((a, i) => {
                        const b = selectedPiece.pts[(i + 1) % selectedPiece.pts.length];
                        if (px(a, b) < 28) return null;
                        return (
                          <circle
                            key={`m-${i}`}
                            data-mid={i}
                            cx={(a[0] + b[0]) / 2}
                            cy={((a[1] + b[1]) / 2) * sy}
                            r={4 * unit}
                            vectorEffect="non-scaling-stroke"
                            className="cursor-copy fill-white stroke-primary-700"
                          />
                        );
                      })}
                    {selectedPiece.pts.map((a, i) => (
                      <circle
                        key={`v-${i}`}
                        data-vertex={i}
                        cx={a[0]}
                        cy={a[1] * sy}
                        r={6 * unit}
                        strokeWidth={2}
                        vectorEffect="non-scaling-stroke"
                        className="cursor-move fill-primary-600 stroke-white"
                      />
                    ))}
                  </>
                )}
                {draft.length > 0 && (
                  <g className="pointer-events-none">
                    <polyline
                      points={points(hover ? [...draft, hover] : draft)}
                      fill="none"
                      strokeWidth={2}
                      vectorEffect="non-scaling-stroke"
                      className="stroke-red-600"
                    />
                    {draft.map((a, i) => (
                      <circle
                        key={i}
                        cx={a[0]}
                        cy={a[1] * sy}
                        r={(i === 0 ? 6 : 3.5) * unit}
                        strokeWidth={2}
                        vectorEffect="non-scaling-stroke"
                        className={i === 0 ? "fill-white stroke-red-600" : "fill-red-600 stroke-white"}
                      />
                    ))}
                  </g>
                )}
                {rect && (
                  <rect
                    x={Math.min(rect.from[0], rect.to[0])}
                    y={Math.min(rect.from[1], rect.to[1]) * sy}
                    width={Math.abs(rect.from[0] - rect.to[0])}
                    height={Math.abs(rect.from[1] - rect.to[1]) * sy}
                    fillOpacity={0.2}
                    strokeWidth={2}
                    vectorEffect="non-scaling-stroke"
                    className="pointer-events-none fill-red-500 stroke-red-600"
                  />
                )}
              </svg>
            </div>
            {!canDraw && (
              <div className="absolute inset-0 flex flex-col items-center justify-center gap-2 bg-gray-100 p-4 text-center">
                <p className={ui.body}>이 공연에는 깔아 둘 좌석표가 없어요. PC에 있는 좌석표 이미지를 골라 주세요.</p>
                <button type="button" className={button.solid} onClick={() => fileRef.current?.click()}>
                  좌석표 이미지 고르기
                </button>
                <p className={ui.hint}>고른 이미지는 이 화면에서만 쓰고 서버로 보내지 않아요.</p>
              </div>
            )}
          </div>

          <aside className="flex max-h-[45%] w-full shrink-0 flex-col gap-3 overflow-y-auto border-t border-gray-200 p-3 md:max-h-none md:w-72 md:border-t-0 md:border-l" aria-label="구역 이름">
            <p className={ui.hint}>
              {TOOLS.find((t) => t.id === tool)?.help} 휠로 확대하고{tool === "rect" ? " 가운데 버튼으로 끌면" : " 빈 곳을 끌면"} 화면이 움직여요.
            </p>
            {message && (
              <p className={ui.notice} role="status">
                {message}
              </p>
            )}
            {selectedPiece ? (
              <div className="flex flex-col gap-1.5">
                <label htmlFor="zone-draw-name" className={ui.label}>
                  고른 도형의 구역 이름
                </label>
                <div className="flex gap-1">
                  <input
                    ref={nameRef}
                    id="zone-draw-name"
                    className={nameError ? input.invalid : input.normal}
                    value={name}
                    maxLength={30}
                    autoComplete="off"
                    placeholder="예: 41"
                    aria-invalid={!!nameError}
                    aria-describedby={nameError ? "zone-draw-name-error" : undefined}
                    onChange={(e) => {
                      setName(e.target.value);
                      setNameError("");
                    }}
                    onKeyDown={(e) => {
                      if (e.key === "Enter" && !e.nativeEvent.isComposing) {
                        e.preventDefault();
                        giveName(name);
                      }
                    }}
                  />
                  <button type="button" className={button.solid} onClick={() => giveName(name)}>
                    이름 붙이기
                  </button>
                </div>
                {nameError && (
                  <p id="zone-draw-name-error" className={ui.fieldError}>
                    {nameError}
                  </p>
                )}
                <p className={ui.hint}>이미 있는 이름을 적으면 그 구역의 조각으로 합쳐져요.</p>
                <button type="button" className={`${button.dangerOutline} self-start`} onClick={removeSelected}>
                  이 도형 지우기
                </button>
              </div>
            ) : (
              <p className={ui.body}>도형을 그리면 여기에서 구역 이름을 붙여요.</p>
            )}

            <div className="flex flex-col gap-1">
              <h3 className={ui.label}>아직 도형이 없는 구역 {shapeless.length}개</h3>
              {shapeless.length > 0 && (
                <>
                  <p className={ui.hint}>도형을 그린 뒤 아래 이름을 누르면 바로 붙어요.</p>
                  <div className="flex flex-wrap gap-1">
                    {shapeless.map((z) => (
                      <button key={z.id} type="button" className={button.outline} disabled={!selectedPiece} onClick={() => giveName(z.name)}>
                        {z.name.trim() || "(이름 없음)"}
                      </button>
                    ))}
                  </div>
                </>
              )}
            </div>
            <p className={ui.muted}>
              도형이 있는 구역 {shaped}개 · 도형 {doc.pieces.length}개{unnamed.length > 0 ? ` · 이름 없는 도형 ${unnamed.length}개` : ""}
            </p>
            {doc.pieces.length > 0 && (
              <button
                type="button"
                className={`${button.dangerOutline} self-start`}
                onClick={() => {
                  commit(prune({ ...doc, pieces: [] }));
                  select(null);
                  setMessage("도형을 모두 지웠어요. 구역 이름은 남아 있어요.");
                }}
              >
                도형 모두 지우기
              </button>
            )}
            {local && <p className={ui.hint}>PC 이미지는 저장되지 않아서 이용자에게는 색 블록 지도로 보여요.</p>}
          </aside>
        </div>
      </div>
    </dialog>,
    document.body
  );
}
