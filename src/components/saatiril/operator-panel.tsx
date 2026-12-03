'use client'

import {
  useCallback,
  useEffect,
  useMemo,
  useRef,
  useState,
  type CSSProperties,
} from 'react'
import { createPortal } from 'react-dom'
import { Card, CardContent } from '@/components/ui/card'
import { Button } from '@/components/ui/button'
import { Badge } from '@/components/ui/badge'
import { ScrollArea } from '@/components/ui/scroll-area'
import { Input } from '@/components/ui/input'
import {
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
} from '@/components/ui/select'
import {
  Camera,
  CheckCircle2,
  Clock,
  Loader2,

  Search,
  User,
  Video,
  VideoOff,
  Aperture,
  Frame,
  List,
  X,
  SwitchCamera,
  Brain,
  Sparkles,
  Zap,
  Timer,
  Hand,
  FlipHorizontal2,
  Grid3x3,
  Maximize,
  Minimize,
  Cast,
  Copy,
  Check,
  Monitor,
  PowerOff,
  FolderOpen,
} from 'lucide-react'
import {
  useSaatirilStore,
  type Student,
  type StudentStatus,
  type PhotoHistoryItem,
  type CameraMode,
  mergeDatabases,
  stripFrameForSync,
  preserveFrameOnSync,
  preservePhotoHistoryOnSync,
  mergeCaptureVersions,
  isPhotoshootMode,
  isDualPhotoshootMode,
  channelCount,
} from '@/store/use-saatiril-store'
import { emitLocal, onLocal, offLocal, getSocket } from '@/lib/socket'
import { useIsMobile } from '@/hooks/use-mobile'
import { useAIDetection, type AIMomentEvent } from '@/hooks/use-ai-detection'
import { usePalmDetection } from '@/hooks/use-palm-detection'
import { useHardwareShutter } from '@/hooks/use-hardware-shutter'
import { useToast } from '@/hooks/use-toast'
import { ResizablePanelGroup, ResizablePanel, ResizableHandle } from '@/components/ui/resizable'

// ─── Theme tokens ───────────────────────────────────────────────────────────
const THEME = {
  bg: '#1a0b2e',
  panel: '#2a164a',
  card: '#3b2263',
  border: '#533485',
  gold: '#d4af37',
  muted: '#c4b5fd',
  red: '#ef4444',
  emerald: '#4ade80',
  cyan: '#06b6d4',
} as const

// Status text for the error codes reported by the main process
// (electron/ffmpeg-capture.ts) when the EOS live view cannot start.
const EOS_LIVE_VIEW_ERRORS: Record<string, string> = {
  'unsupported-platform': 'Live View EOS hanya tersedia di Windows — webcam aktif.',
  'ffmpeg-not-found': 'FFmpeg bawaan Saatiril tidak ditemukan — webcam aktif.',
  'no-window': 'Window live view kamera tidak ditemukan — webcam aktif.',
  'live-view-closed': 'Window live view kamera belum terbuka — webcam aktif.',
  'window-not-found': 'Window yang dipilih sudah tidak ada — webcam aktif.',
  'capture-failed': 'EOS Live View gagal — webcam aktif.',
}

// One entry of the window picker (electron/ffmpeg-capture.ts → listCaptureWindows).
type EosPickerWindow = { id: string; name: string; rank: number; thumbnail?: string }

// Ranks the main process starts without asking (AUTO_START_MAX_RANK there):
// a live view window, or Imaging Edge's remote shooting window "Remote".
const EOS_LIKELY_LIVE_VIEW_MAX_RANK = 1

// ─── EOS live view: crop of the live display area ──────────────────────────
// The captured window (Imaging Edge "Remote", EOS Utility "Remote Live View")
// wraps the live view picture in the camera software's own interface: title
// bar, menu, setting panels, black letterbox. The saved photo comes from the
// camera's own file via the hot folder and fills the frame — the live view
// must show the same: only the "Display Live View" area of the window,
// centred, whatever the panel layout and however dark the scene.
// That area is found by what makes it special: it is the only part of the
// window that changes between two frames (camera noise and motion). The
// window's own interface is re-captured pixel-identically every frame — dark
// or bright — so a change test finds the picture where a brightness test
// (tried before) misread a dark scene as margins and zoomed into its subject.
type EosArea = { sx: number; sy: number; sw: number; sh: number; nw: number; nh: number }
type EosCrop = EosArea | null
type EosFrameSample = { nw: number; nh: number; w: number; h: number; lum: Uint8ClampedArray }

// the grid two frames are compared on: fine enough that the noise of a live
// camera survives the downscale (each cell ≈ 3×3 stream pixels)
const EOS_CROP_SAMPLE_PX = 480
// a luminance change that counts as a live signal. A still window interface
// is re-compressed identically frame to frame and stays 0; the noise of a
// live camera is ±1…3 even on a completely still scene.
const EOS_CROP_DIFF = 1
// A live display area never covers only a sliver of the window; a smaller
// find is rejected and the untrimmed view is kept
const EOS_CROP_MIN_FRACTION = 0.2
// A measurement far from what is on screen is only applied once this many
// consecutive pairs propose the same area: the camera software's own UI gets
// busy right after a shot (a thumbnail drops into the film strip, reviewing
// the strip scrolls it) and must not bring the black margins back; a real
// layout change, in turn, is proposed again every second and applies after
// this many seconds.
const EOS_CROP_CONFIRM_PAIRS = 3

// ── Variance-based display area fallback ───────────────────────────────────
// The motion-based detector (detectEosDisplayArea) is the primary method — it
// finds the live area by what CHANGES between two frames (camera noise). But
// it fails when (a) the scene is very still, (b) JPEG compression at q:v 5
// smoothed the noise to < 1 luminance diff, or (c) the camera is in a low-noise
// mode. In those cases the crop is never detected → black margins stay on
// screen forever.
//
// The fallback: find the bounding box of HIGH-VARIANCE columns/rows in a
// single frame. Black margins (including JPEG-noisy ones) have uniform
// luminance → low per-column variance. Image content — even a dark scene —
// has varying detail → high variance. This is strictly more robust than a
// fixed brightness threshold: JPEG compression at q:v 5 lifts "black" bars to
// luminance 1-3 (breaking a threshold of 4), but the bar's per-column RANGE
// stays ≤ 3 (uniform noise), while image content's range is 10+.
//
// CRITICAL for the rotated-portrait case (Sony 16:9 rotated clockwise →
// pillarboxed: black bars left + right, image in centre): the bar columns
// have low range, the centre columns have high range → the bounding box
// correctly finds the centre strip. A brightness threshold would either miss
// a dark scene (threshold too high) or include the JPEG-noisy bars (threshold
// too low).
const EOS_VARIANCE_THRESHOLD = 8  // JPEG noise in bars = range ≤ 3; image content = range 10+
// How many consecutive 1 Hz samples must be PURE BLACK (max luminance ≤ 2)
// before the stream is declared dead and the FFmpeg capture is auto-restarted.
// 5 seconds covers a transient stall; longer would lose the operator's trust.
const EOS_BLACK_FRAME_RESTART = 5
// Centering tolerance: if the detected display area's centre is within this
// fraction of the window's centre on BOTH axes, the image is "centered" and
// object-cover already shows it correctly (it fills the box and crops the
// overflow — for pillarboxed content that's the black bars on the sides).
// In that case NO crop is applied → no flickering from re-detection. Crop is
// only applied when the image is genuinely off-centre (UI panel on one side).
const EOS_CENTERED_TOLERANCE = 0.06

/** True when the crop area's centre is within EOS_CENTERED_TOLERANCE of the window centre on both axes. */
function isCropCentered(area: EosArea): boolean {
  const cx = (area.sx + area.sw / 2) / area.nw
  const cy = (area.sy + area.sh / 2) / area.nh
  return Math.abs(cx - 0.5) <= EOS_CENTERED_TOLERANCE && Math.abs(cy - 0.5) <= EOS_CENTERED_TOLERANCE
}

/** Draws the current live frame onto the comparison grid. */
function sampleEosFrame(img: HTMLImageElement): EosFrameSample | null {
  const nw = img.naturalWidth
  const nh = img.naturalHeight
  if (!nw || !nh) return null
  const scale = Math.min(1, EOS_CROP_SAMPLE_PX / Math.max(nw, nh))
  const w = Math.max(16, Math.round(nw * scale))
  const h = Math.max(16, Math.round(nh * scale))
  const canvas = document.createElement('canvas')
  canvas.width = w
  canvas.height = h
  const ctx = canvas.getContext('2d', { willReadFrequently: true })
  if (!ctx) return null
  ctx.drawImage(img, 0, 0, w, h)
  let data: Uint8ClampedArray
  try {
    data = ctx.getImageData(0, 0, w, h).data
  } catch {
    return null // an unreadable (cross-origin) stream — keep the plain view
  }
  const lum = new Uint8ClampedArray(w * h)
  for (let i = 0; i < w * h; i++) {
    const p = i * 4
    lum[i] = 0.299 * data[p] + 0.587 * data[p + 1] + 0.114 * data[p + 2]
  }
  return { nw, nh, w, h, lum }
}

/** The live display area: the span that changed between the two samples. */
function detectEosDisplayArea(prev: EosFrameSample, cur: EosFrameSample): EosCrop {
  if (prev.w !== cur.w || prev.h !== cur.h) return null
  const { w, h, lum } = cur
  const p = prev.lum
  const colChanged = new Array<number>(w).fill(0)
  const rowChanged = new Array<number>(h).fill(0)
  let changed = 0
  for (let y = 0; y < h; y++) {
    for (let x = 0; x < w; x++) {
      const i = y * w + x
      if (Math.abs(lum[i] - p[i]) >= EOS_CROP_DIFF) {
        colChanged[x]++
        rowChanged[y]++
        changed++
      }
    }
  }
  // nothing worth measuring: the stream just started, is frozen, or shows
  // no camera — keep the previous view instead of guessing
  if (changed < w * h * 0.004) return null

  // per axis: the span of the lines that changed, weighted by how much of
  // them changed. The 1st/99th percentile cut ignores lone blinkers (a busy
  // cursor, a status dot) that carry far under 1% of the change.
  const span = (counts: number[]): [number, number] | null => {
    let weight = 0
    for (const c of counts) weight += c
    if (!weight) return null
    const at = (share: number) => {
      let acc = 0
      const edge = weight * share
      for (let i = 0; i < counts.length; i++) {
        acc += counts[i]
        if (acc >= edge) return i
      }
      return counts.length - 1
    }
    return [at(0.01), at(0.99)]
  }
  const cols = span(colChanged)
  const rows = span(rowChanged)
  if (!cols || !rows) return null

  const sx = Math.max(0, Math.floor((cols[0] / w) * cur.nw))
  const sy = Math.max(0, Math.floor((rows[0] / h) * cur.nh))
  const sw = Math.max(1, Math.min(cur.nw - sx, Math.ceil(((cols[1] - cols[0] + 1) / w) * cur.nw)))
  const sh = Math.max(1, Math.min(cur.nh - sy, Math.ceil(((rows[1] - rows[0] + 1) / h) * cur.nh)))
  // the live area covers (almost) the whole window → nothing worth trimming
  if (sw >= cur.nw * 0.98 && sh >= cur.nh * 0.98) return null
  // a sliver means the detection ran on a frame pair without a live picture
  if (sw < cur.nw * EOS_CROP_MIN_FRACTION || sh < cur.nh * EOS_CROP_MIN_FRACTION) return null
  return { sx, sy, sw, sh, nw: cur.nw, nh: cur.nh }
}

/**
 * Variance-based display area detection (FALLBACK — more robust than brightness).
 *
 * Finds the bounding box of columns/rows whose luminance RANGE exceeds the
 * JPEG-noise floor. Black margins (even JPEG-noisy ones) have uniform luminance
 * → range ≤ 3. Image content — even a dark scene — has varying detail → range
 * 10+. This correctly handles:
 *   - Pillarboxed rotated content (black bars left/right, image in centre)
 *   - Dark scenes (variance is relative, not absolute)
 *   - JPEG q:v 5 noise in bars (uniform noise = low range, excluded)
 *
 * Used when motion detection returns null AND no crop is stored yet.
 */
function detectEosDisplayAreaByVariance(sample: EosFrameSample): EosCrop {
  const { w, h, lum, nw, nh } = sample
  // Per-column luminance range: high range = image content, low = bar
  let minX = w, maxX = -1
  for (let x = 0; x < w; x++) {
    let mn = 255, mx = 0
    for (let y = 0; y < h; y++) {
      const v = lum[y * w + x]
      if (v < mn) mn = v
      if (v > mx) mx = v
    }
    if (mx - mn > EOS_VARIANCE_THRESHOLD) {
      if (x < minX) minX = x
      if (x > maxX) maxX = x
    }
  }
  // Per-row luminance range
  let minY = h, maxY = -1
  for (let y = 0; y < h; y++) {
    const row = y * w
    let mn = 255, mx = 0
    for (let x = 0; x < w; x++) {
      const v = lum[row + x]
      if (v < mn) mn = v
      if (v > mx) mx = v
    }
    if (mx - mn > EOS_VARIANCE_THRESHOLD) {
      if (y < minY) minY = y
      if (y > maxY) maxY = y
    }
  }
  if (maxX < 0 || maxY < 0) return null // no content at all — completely black / uniform
  const sx = Math.max(0, Math.floor((minX / w) * nw))
  const sy = Math.max(0, Math.floor((minY / h) * nh))
  const sw = Math.max(1, Math.min(nw - sx, Math.ceil(((maxX - minX + 1) / w) * nw)))
  const sh = Math.max(1, Math.min(nh - sy, Math.ceil(((maxY - minY + 1) / h) * nh)))
  if (sw >= nw * 0.98 && sh >= nh * 0.98) return null // covers whole window → nothing to trim
  if (sw < nw * EOS_CROP_MIN_FRACTION || sh < nh * EOS_CROP_MIN_FRACTION) return null
  return { sx, sy, sw, sh, nw, nh }
}

/** Positions the live image so the cropped picture area fills the frame (cover). */
function eosCropStyle(crop: NonNullable<EosCrop>, boxAspect: number): CSSProperties {
  const { sx, sy, sw, sh, nw, nh } = crop
  const cropAspect = sw / sh
  // the crop fills the box on both axes (cover): overflowing on one of them
  const cropW = Math.max(1, cropAspect / boxAspect) // crop width, in box widths
  const cropH = Math.max(1, boxAspect / cropAspect) // crop height, in box heights
  const imgW = (cropW * nw) / sw // the whole image, same unit
  const imgH = (cropH * nh) / sh
  // the crop sits centred in the box; the image is shifted by the crop's
  // offset inside it — everything in percentages of the camera view
  return {
    left: `${(((1 - cropW) / 2 - (sx / nw) * imgW) * 100).toFixed(3)}%`,
    top: `${(((1 - cropH) / 2 - (sy / nh) * imgH) * 100).toFixed(3)}%`,
    width: `${(imgW * 100).toFixed(3)}%`,
    height: `${(imgH * 100).toFixed(3)}%`,
    // the image is deliberately larger than the camera view — the base
    // stylesheet would cap it at 100% and squash it
    maxWidth: 'none',
    maxHeight: 'none',
  }
}

// ─── EOS live view: window picker ─────────────────────────────────────────
// Fallback of the automatic window detection: a preview of every open
// window, the likely live view windows first. Shown in a portal so the panel
// it is opened from cannot clip it.
function EosWindowPicker({ hint, windows, busy, error, canRetry, onPick, onRefresh, onRetry, onClose }: {
  hint: string
  windows: EosPickerWindow[] | null // null = still reading the list
  busy: string // title of the window being started
  error: string
  canRetry: boolean // nothing is running → the automatic start can be repeated
  onPick: (name: string) => void
  onRefresh: () => void
  onRetry: () => void
  onClose: () => void
}) {
  useEffect(() => {
    const onKey = (e: KeyboardEvent) => { if (e.key === 'Escape') onClose() }
    window.addEventListener('keydown', onKey)
    return () => window.removeEventListener('keydown', onKey)
  }, [onClose])

  const buttonClass =
    'rounded px-3 py-1.5 text-[11px] font-bold cursor-pointer transition-colors hover:brightness-110 disabled:opacity-50 disabled:cursor-not-allowed'
  return (
    <div
      className="fixed inset-0 z-[9999] flex items-center justify-center p-4"
      style={{ backgroundColor: 'rgba(10, 4, 24, 0.85)' }}
      onClick={onClose}
    >
      <div
        className="w-full max-w-3xl max-h-[92vh] flex flex-col rounded-xl overflow-hidden"
        style={{ backgroundColor: THEME.panel, border: `1px solid ${THEME.border}` }}
        onClick={(e) => e.stopPropagation()}
      >
        <div className="flex items-start justify-between gap-3 px-4 pt-3 pb-2" style={{ borderBottom: `1px solid ${THEME.border}` }}>
          <div className="min-w-0">
            <div className="text-sm font-bold text-white">Pilih window live view kamera</div>
            <div className="text-[11px] mt-0.5" style={{ color: THEME.muted }}>
              {hint || 'Klik gambar window yang menampilkan live view kamera.'}
            </div>
          </div>
          <button
            onClick={onClose}
            title="Tutup"
            className="shrink-0 cursor-pointer rounded p-1 hover:bg-white/10"
            style={{ color: THEME.muted }}
          >
            <X className="size-4" />
          </button>
        </div>

        {error && (
          <div
            className="mx-4 mt-3 px-3 py-1.5 rounded text-[11px]"
            style={{ backgroundColor: `${THEME.red}22`, color: THEME.red, border: `1px solid ${THEME.red}66` }}
          >
            {error}
          </div>
        )}

        <div className="flex-1 overflow-y-auto p-4">
          {windows === null ? (
            <div className="flex items-center justify-center gap-2 py-10 text-sm" style={{ color: THEME.muted }}>
              <Loader2 className="size-4 animate-spin" /> Membaca daftar window...
            </div>
          ) : windows.length === 0 ? (
            <div className="py-10 text-center text-sm" style={{ color: THEME.muted }}>
              Tidak ada window lain yang bisa ditangkap.
            </div>
          ) : (
            <div className="grid grid-cols-2 sm:grid-cols-3 md:grid-cols-4 gap-3">
              {windows.map((w) => {
                const likely = w.rank <= EOS_LIKELY_LIVE_VIEW_MAX_RANK
                const title = w.name.length > 48 ? w.name.slice(0, 47) + '…' : w.name
                return (
                  <button
                    key={w.id}
                    type="button"
                    onClick={() => onPick(w.name)}
                    disabled={busy !== ''}
                    title={w.name}
                    className="flex flex-col rounded-lg overflow-hidden text-left cursor-pointer transition-colors hover:brightness-110 disabled:opacity-50 disabled:cursor-not-allowed"
                    style={{ backgroundColor: THEME.bg, border: `1px solid ${likely ? THEME.emerald : THEME.border}` }}
                  >
                    <div className="w-full aspect-video flex items-center justify-center" style={{ backgroundColor: '#000' }}>
                      {w.thumbnail ? (
                        <img src={w.thumbnail} alt={w.name} draggable={false} className="w-full h-full object-contain" />
                      ) : (
                        <Monitor className="size-6" style={{ color: THEME.muted }} />
                      )}
                    </div>
                    <div className="px-2 py-1.5 flex items-center gap-1.5 min-w-0">
                      {busy === w.name ? (
                        <Loader2 className="size-3 shrink-0 animate-spin" style={{ color: THEME.emerald }} />
                      ) : likely ? (
                        <Check className="size-3 shrink-0" style={{ color: THEME.emerald }} />
                      ) : null}
                      <span className="text-[10px] font-semibold truncate" style={{ color: likely ? THEME.emerald : THEME.muted }}>
                        {title}
                      </span>
                    </div>
                  </button>
                )
              })}
            </div>
          )}
        </div>

        <div className="flex flex-wrap items-center justify-end gap-2 px-4 py-3" style={{ borderTop: `1px solid ${THEME.border}` }}>
          <button
            onClick={onRefresh}
            disabled={busy !== ''}
            className={buttonClass}
            style={{ backgroundColor: THEME.card, color: THEME.muted, border: `1px solid ${THEME.border}` }}
          >
            Segarkan
          </button>
          {canRetry && (
            <button
              onClick={onRetry}
              disabled={busy !== ''}
              className={buttonClass}
              style={{ backgroundColor: `${THEME.cyan}22`, color: THEME.cyan, border: `1px solid ${THEME.cyan}` }}
            >
              Coba Lagi (Otomatis)
            </button>
          )}
          <button
            onClick={onClose}
            disabled={busy !== ''}
            className={buttonClass}
            style={{ backgroundColor: THEME.card, color: THEME.muted, border: `1px solid ${THEME.border}` }}
          >
            Batal
          </button>
        </div>
      </div>
    </div>
  )
}

// ─── Shutter mode types ────────────────────────────────────────────────────
type ShutterMode = 'manual' | 'timer-3' | 'timer-5' | 'timer-10' | 'ai'

const SHUTTER_MODES: { id: ShutterMode; label: string; shortLabel: string; icon: React.ReactNode; modesAllowed?: CameraMode[] }[] = [
  { id: 'manual', label: 'Manual', shortLabel: 'Manual', icon: <Camera className="size-3" /> },
  { id: 'timer-3', label: 'Timer 3 detik', shortLabel: '3s', icon: <Timer className="size-3" /> },
  { id: 'timer-5', label: 'Timer 5 detik', shortLabel: '5s', icon: <Timer className="size-3" /> },
  { id: 'timer-10', label: 'Timer 10 detik', shortLabel: '10s', icon: <Timer className="size-3" /> },
  { id: 'ai', label: 'AI Pintar', shortLabel: 'AI', icon: <Brain className="size-3" />, modesAllowed: ['single', 'dual'] },
]

function getTimerDuration(mode: ShutterMode): number {
  switch (mode) {
    case 'timer-3': return 3
    case 'timer-5': return 5
    case 'timer-10': return 10
    default: return 0
  }
}

function isTimerMode(mode: ShutterMode): boolean {
  return mode === 'timer-3' || mode === 'timer-5' || mode === 'timer-10'
}

// ─── Filter preset map ──────────────────────────────────────────────────────
const PRESET_FILTERS: Record<string, string> = {
  original: 'none',
  studio: 'brightness(1.1) contrast(1.05) saturate(1.1)',
  cinematic: 'sepia(0.15) contrast(1.1) brightness(0.95) saturate(1.3)',
  pro: 'contrast(1.25) brightness(1.05) saturate(1.15)',
  vivid: 'brightness(1.08) contrast(1.12) saturate(1.45) hue-rotate(5deg)',
  softPortrait: 'brightness(1.12) contrast(0.92) saturate(1.08) sepia(0.08)',
  classicFilm: 'brightness(1.02) contrast(1.15) saturate(0.85) sepia(0.2)',
  dramaticBW: 'brightness(1.05) contrast(1.35) saturate(0) grayscale(1)',
  warmSunset: 'brightness(1.06) contrast(1.08) saturate(1.3) sepia(0.18) hue-rotate(-10deg)',
}

// ─── High-quality capture helpers (FULL HD professional output) ─────────────
// JPEG quality 0.97 preserves maximum fine detail (skin texture, fabric
// weave, cap tassels, diploma text). A 1920×1440 webcam/capture-card frame at
// 0.97 is ~600 KB–1 MB (the hardware limit at FULL HD). A native 6000×4000
// DSLR crop at 2:3 (2667×4000 = 10.6 MP) is ~3–6 MB — true professional print
// quality. Pair with imageSmoothingQuality='high' for Lanczos resampling.
const CAPTURE_JPEG_QUALITY = 0.97
const CAPTURE_TARGET_WIDTH = 1920       // webcam / capture-card — FULL HD (hardware limit)
// DSLR hot-folder: preserve FULL NATIVE sensor resolution after centre-crop.
// A Canon 750D (6000×4000) cropped to 2:3 portrait = 2667×4000 (10.6 MP) —
// well under the cap, so native detail is preserved. HOTFOLDER_MAX_WIDTH only
// guards against extreme cameras (>50 MP medium-format) that would blow up
// canvas memory (~96 MB per 6000×4000 RGBA + same again for the sharpen temp).
const HOTFOLDER_MAX_WIDTH = 5000

// Mild unsharp-mask convolution for a crisp, professional look. Applied AFTER
// the drawImage + preset filter, BEFORE the frame overlay. Implemented as an
// SVG feConvolveMatrix referenced via ctx.filter — GPU-accelerated in Chromium
// (Electron). Kernel: centre 2.6, neighbours −0.4 → boosts edges, no halos.
const SHARPEN_SVG =
  '<svg xmlns="http://www.w3.org/2000/svg">' +
  '<filter id="s">' +
  '<feConvolveMatrix order="3" preserveAlpha="true" ' +
  'kernelMatrix="0 -0.4 0 -0.4 2.6 -0.4 0 -0.4 0"/>' +
  '</filter></svg>'
const SHARPEN_FILTER = `url("data:image/svg+xml;utf8,${encodeURIComponent(SHARPEN_SVG)}#s")`

/** Enable Lanczos-quality resampling on a 2D context (call before drawImage). */
function enableHighQualityCapture(ctx: CanvasRenderingContext2D): CanvasRenderingContext2D {
  ctx.imageSmoothingEnabled = true
  ctx.imageSmoothingQuality = 'high'
  return ctx
}

/**
 * Apply a mild sharpening pass to the current canvas content. Uses a temp
 * canvas because a canvas cannot be both the source and destination of a
 * filtered drawImage. No-op if the SVG filter is unsupported (older builds) —
 * the high-quality smoothing + 0.97 JPEG already deliver a major upgrade.
 */
function applyCaptureSharpening(ctx: CanvasRenderingContext2D, canvas: HTMLCanvasElement): void {
  try {
    const tmp = document.createElement('canvas')
    tmp.width = canvas.width
    tmp.height = canvas.height
    const tctx = tmp.getContext('2d')
    if (!tctx) return
    tctx.drawImage(canvas, 0, 0)
    ctx.save()
    ctx.filter = SHARPEN_FILTER
    ctx.clearRect(0, 0, canvas.width, canvas.height)
    ctx.drawImage(tmp, 0, 0)
    ctx.restore()
  } catch {
    // SVG convolution unsupported — silently skip
  }
}

// ─── Ratio parser ───────────────────────────────────────────────────────────
function parseRatio(ratioStr: string): number {
  const parts = ratioStr.split(':')
  if (parts.length === 2) {
    const w = parseFloat(parts[0])
    const h = parseFloat(parts[1])
    if (w > 0 && h > 0) return w / h
  }
  return 4 / 3
}

// ─── Helpers ────────────────────────────────────────────────────────────────
// DEFENSIVE: nama/nim can be undefined if a photoHistory entry got corrupted
// during reset+retake cycles. Never let .trim() crash the whole app.
// (matches Android FilenameUtils.kt after fix in d07fdeb — sanitize + cap
//  nama at 40 chars and fall back to studentId → clock-hex when both sanitize
//  empty so empty Excel rows no longer collide on filenames like "___1_Toga.jpg".)
const MAX_NAMA_LENGTH = 40

function sanitizeNama(nama: string | undefined | null): string {
  return (nama ?? '').trim().replace(/\s+/g, '_').replace(/[^a-zA-Z0-9_]/g, '').slice(0, MAX_NAMA_LENGTH)
}

function sanitizeNim(nim: string | undefined | null): string {
  return (nim ?? '').toString().trim().replace(/[^a-zA-Z0-9_-]/g, '')
}

/** Build the "NIM_Nama" identity part of a filename.
 *  - both present → "NIM_Nama"
 *  - only one present → that part alone (no dangling "_")
 *  - both empty → first 8 chars of studentId, else a clock-derived hex.
 */
function buildIdentityPart(nim: string | undefined, nama: string | undefined, studentId?: string): string {
  const nimPart = sanitizeNim(nim)
  const namaPart = sanitizeNama(nama)
  if (nimPart && namaPart) return `${nimPart}_${namaPart}`
  if (nimPart) return nimPart
  if (namaPart) return namaPart
  const idPart = sanitizeNim(studentId).slice(0, 8)
  return idPart || Date.now().toString(16).slice(-8)
}

/**
 * Build a versioned filename for standard mode (Toga + Ijazah).
 * version: 1 = first capture, 2+ = retake after MC reset.
 * v1 → `NIM_Nama_1_Toga.jpg` (no version suffix for backwards compat)
 * v2 → `NIM_Nama_1_Toga_v2.jpg`, v3 → `..._v3.jpg`, …
 */
function buildFilename(nim: string | undefined, nama: string | undefined, suffix: number, type: string, version: number = 1, studentId?: string): string {
  const base = `${buildIdentityPart(nim, nama, studentId)}_${suffix}_${type}`
  return version > 1 ? `${base}_v${version}.jpg` : `${base}.jpg`
}

/**
 * Build a versioned filename for photoshoot mode.
 * version: 1 = first capture, 2+ = retake after MC reset.
 * v1 → `NIM_Nama.jpg` or `NIM_Nama_Ch2.jpg` (no version suffix)
 * v2 → `NIM_Nama_v2.jpg` or `NIM_Nama_Ch2_v2.jpg`, …
 */
function buildPhotoshootFilename(nim: string | undefined, nama: string | undefined, channel: number, version: number = 1, studentId?: string): string {
  const base = buildIdentityPart(nim, nama, studentId)
  const withCh = channel > 1 ? `${base}_Ch${channel}` : base
  return version > 1 ? `${withCh}_v${version}.jpg` : `${withCh}.jpg`
}

function isActiveStatus(status: StudentStatus): boolean {
  return status.startsWith('active')
}

function getActiveChannel(status: StudentStatus): number | null {
  if (!isActiveStatus(status)) return null
  const ch = status.split('_')[1]
  return ch ? parseInt(ch, 10) : null
}

function statusLabel(status: StudentStatus): string {
  if (status === 'pending') return 'Menunggu'
  if (status === 'sent') return 'Dikirim'
  if (status === 'done') return 'Selesai'
  const ch = getActiveChannel(status)
  return ch != null ? `Foto Ch.${ch}` : 'Aktif'
}

function fitAspectRatio(
  availW: number,
  availH: number,
  ratio: number,
): { width: number; height: number } {
  const hFromW = availW / ratio
  if (hFromW <= availH) {
    return { width: availW, height: hFromW }
  }
  const wFromH = availH * ratio
  return { width: wFromH, height: availH }
}

// ─── Capture state machine ──────────────────────────────────────────────────
type CapturePhase = 'standby' | 'ready-1' | 'ready-2' | 'sending'

// ─── Video device info ──────────────────────────────────────────────────────
interface VideoDeviceInfo {
  deviceId: string
  label: string
}

// ─── Socket event data shapes ───────────────────────────────────────────────
interface McCallData {
  student: Student
  channel: number
}

interface SyncDbData {
  project: {
    id: string
    name: string
    config: {
      mode: CameraMode
      ratio: string
      preset: string
      targetFolder: string
      frame: string | null
    }
    database: Student[]
    photoHistory: PhotoHistoryItem[]
  }
}

// ─── Component ──────────────────────────────────────────────────────────────

// STABLE empty array for the per-channel opCapturedPhotos selector fallback.
// MUST be module-level (not `?? []` inline) so the selector returns the SAME
// reference every call. `useSyncExternalStore` (Zustand v4) compares snapshots
// via Object.is — a new `[]` each call triggers infinite re-render → React
// error #185 "Maximum update depth exceeded". This constant is never mutated.
const EMPTY_PHOTOS: string[] = []

export interface OperatorPanelProps {
  isAppFullscreen?: boolean
  onToggleAppFullscreen?: () => void
  /**
   * Whether the camera should be active (getUserMedia held). When false, the
   * camera tracks are released so ANOTHER app (e.g. the Operator Electron App
   * on the same laptop) can use the camera. The admin's portable.exe passes
   * cameraActive={activeView === 'live'} so its (always-mounted) OperatorPanel
   * only holds the camera when the admin is actually viewing the Operator —
   * freeing it for the Operator App while the admin is on the Admin/MC tab.
   * The Operator Electron App uses the default (true) since it's the main view.
   * Socket listeners + state (mcCallBuffer etc.) stay active regardless.
   */
  cameraActive?: boolean
  /**
   * Per-instance channel override. In dual-photo / dual-photoshoot mode, the
   * admin's live view renders 2 OperatorPanels side by side (50/50): the
   * left one with channel={1} (Jalur 1, camera 1) + the right one with
   * channel={2} (Jalur 2, camera 2). This overrides the store's myChannel
   * for ALL this instance's logic — channelStudents, opCurrentTarget,
   * handleMcCall (accepts only its channel's MC_CALL), camera
   * selectedDeviceId (auto-distributed per-channel), finalizeCapture emits
   * (STUDENT_DONE + PHOTOS_SAVED carry this channel). When omitted, the
   * store's myChannel is used (single-channel / default behaviour).
   */
  channel?: number
}

export function OperatorPanel({ isAppFullscreen = false, onToggleAppFullscreen, cameraActive = true, channel }: OperatorPanelProps) {
  const isMobile = useIsMobile()
  const { toast } = useToast()

  // ── Store ────────────────────────────────────────────────────────────────
  const currentProject = useSaatirilStore((s) => s.currentProject)
  // Boolean mirror — used as a dep in the camera useEffect so the camera
  // re-starts when the project loads (the <video> element isn't rendered while
  // !currentProject — the 'Belum ada proyek aktif' screen shows instead, so
  // videoRef.current is null + the stream can't attach). When the project
  // loads, hasProject flips false→true → the useEffect re-runs → startCamera
  // re-obtains the stream + attaches it to the now-rendered <video> element.
  // Without this, the camera showed black in wisuda mode (operator started
  // before the project loaded → stream obtained but unattached → video element
  // rendered later but the useEffect didn't re-run → stream stayed unattached).
  const hasProject = !!currentProject
  const storeChannel = useSaatirilStore((s) => s.myChannel)
  // Per-instance channel override (see OperatorPanelProps.channel). When
  // provided, this instance uses the override for ALL its logic. When
  // omitted, fall back to the store's myChannel (single-channel default).
  const myChannel = channel ?? storeChannel
  const setMyChannel = useSaatirilStore((s) => s.setMyChannel)
  // ── Per-channel operator state ──────────────────────────────────────
  // The store keys opCurrentTargets / opCapturedPhotosByChannel by channel so
  // that 2 OperatorPanel instances in the dual 50/50 layout (channel 1 +
  // channel 2) each get their OWN target + photos — when channel 1 captures,
  // channel 2's button + capturePhase stay unaffected (was the user's bug:
  // channel 2's foto button activated + followed channel 1's captures).
  const opCurrentTarget = useSaatirilStore((s) => s.opCurrentTargets[myChannel] ?? null)
  const opCapturedPhotos = useSaatirilStore((s) => s.opCapturedPhotosByChannel[myChannel] ?? EMPTY_PHOTOS)
  const _setOpCurrentTarget = useSaatirilStore((s) => s.setOpCurrentTarget)
  const _addOpCapturedPhoto = useSaatirilStore((s) => s.addOpCapturedPhoto)
  const _resetOpState = useSaatirilStore((s) => s.resetOpState)
  // Wrappers that auto-pass myChannel so existing call sites stay unchanged
  // (setOpCurrentTarget(target) / addOpCapturedPhoto(photo) / resetOpState()
  // all route to THIS channel's slice). useCallback keeps identity stable
  // across renders unless myChannel changes (then dependent useEffects
  // correctly re-sync to the new channel's slice).
  const setOpCurrentTarget = useCallback(
    (target: Student | null) => _setOpCurrentTarget(target, myChannel),
    [_setOpCurrentTarget, myChannel],
  )
  const addOpCapturedPhoto = useCallback(
    (photo: string) => _addOpCapturedPhoto(photo, myChannel),
    [_addOpCapturedPhoto, myChannel],
  )
  const resetOpState = useCallback(
    (channel?: number) => _resetOpState(channel ?? myChannel),
    [_resetOpState, myChannel],
  )
  const updateStudentStatus = useSaatirilStore((s) => s.updateStudentStatus)
  const updateCurrentProject = useSaatirilStore((s) => s.updateCurrentProject)
  const saveProjectsToStorageNow = useSaatirilStore((s) => s.saveProjectsToStorageNow)

  // ── Local state ──────────────────────────────────────────────────────────
  const [videoDevices, setVideoDevices] = useState<VideoDeviceInfo[]>([])
  const [selectedDeviceId, setSelectedDeviceId] = useState<string>('')
  const [cameraAvailable, setCameraAvailable] = useState(false)
  const [flashVisible, setFlashVisible] = useState(false)
  const [sending, setSending] = useState(false)
  const [cameraDims, setCameraDims] = useState({ width: 0, height: 0 })
  const [showQueueOnMobile, setShowQueueOnMobile] = useState(false)
  const [opSearchQuery, setOpSearchQuery] = useState('')
  // Buffer for MC_CALL events that arrive before the database updates via SYNC_DB
  const [mcCallBuffer, setMcCallBuffer] = useState<Student[]>([])
  const isCapturingRef = useRef(false)

  // ── Panel visibility state (toggleable sections) ────────────────────────
  const [showShutterPanel, setShowShutterPanel] = useState(false)
  const [showGridlinePanel, setShowGridlinePanel] = useState(false)
  const [showQueuePanel, setShowQueuePanel] = useState(true)
  const [monitorLocked, setMonitorLocked] = useState(false)

  // ── Gridline overlay state ─────────────────────────────────────────────────
  const [gridlineEnabled, setGridlineEnabled] = useState(true)
  const [gridlineType, setGridlineType] = useState<'thirds' | 'quarters' | 'crosshair' | 'diagonal'>('thirds')
  const [gridlineThickness, setGridlineThickness] = useState<1 | 2 | 3>(1)
  const [gridlineColor, setGridlineColor] = useState<'white' | 'yellow' | 'red' | 'cyan' | 'green'>('white')

  // ── Shutter mode state ───────────────────────────────────────────────────
  const [shutterMode, setShutterMode] = useState<ShutterMode>('manual')
  // ── Camera mirror (flip horizontal) ──
  // Toggles transform: scaleX(-1) on the <video> element so the live preview
  // is mirrored (useful for front-facing cameras OR when the operator prefers
  // a mirrored view). Does NOT affect the captured photo — the canvas draw
  // in handleCapture uses the un-mirrored video frame (so photos are saved
  // correctly oriented).
  const [mirror, setMirror] = useState(false)
  // ── Live Mirror (broadcast camera to /mirror display) ──────────────────
  // When ON, the operator's camera frames are streamed at ~10 FPS to the
  // /mirror page (opened on a separate device or 2nd monitor) so participants
  // can see themselves (mirror) + countdown + flash without disturbing the
  // operator's panel. Emits lan-message events MIRROR_FRAME / MIRROR_COUNTDOWN
  // / MIRROR_CAPTURE on this channel — the /mirror page filters by channel.
  const [liveMirror, setLiveMirror] = useState(false)
  const mirrorIntervalRef = useRef<ReturnType<typeof setInterval> | null>(null)
  const liveMirrorChannelRef = useRef(myChannel)
  useEffect(() => { liveMirrorChannelRef.current = myChannel }, [myChannel])
  // Ref mirror of liveMirror so finalizeCapture (which has a useCallback with
  // a fixed deps array) can read the current value without going stale.
  const liveMirrorRef = useRef(false)
  useEffect(() => { liveMirrorRef.current = liveMirror }, [liveMirror])

  // ── LAN info (Electron IPC) + mirror URL state ─────────────────────────
  // When Live Mirror is ON, we build a copy-paste-ready URL with the laptop's
  // LAN IP so the operator can hand it to participants without manually
  // figuring out the IP. Falls back to window.location.hostname in browser
  // mode (non-Electron).
  const [lanInfo, setLanInfo] = useState<{ httpPort: number; socketPort: number; ips: { name: string; address: string }[] } | null>(null)
  const [mirrorUrl, setMirrorUrl] = useState<string>('')
  const [mirrorCopied, setMirrorCopied] = useState(false)

  useEffect(() => {
    const api = window.saatirilAPI
    if (api?.isElectron && api.getLanInfo) {
      api.getLanInfo().then((info: any) => {
        setLanInfo(info)
        console.log('[SAATIRIL OP] LAN info for mirror:', info)
      }).catch(() => {})
    }
  }, [])

  // Build the /mirror URL based on LAN info (or fallback to window.location).
  // Returns the full URL string including channel + socketPort query params.
  const buildMirrorUrl = useCallback(async () => {
    const api = window.saatirilAPI
    const isElectron = api?.isElectron
    const path = `/mirror`
    const channelParam = `channel=${myChannel}`

    if (isElectron) {
      try {
        const info = lanInfo || (await api.getLanInfo())
        const ips = info.ips
        const lanIP = ips.length > 0 ? ips[0].address : 'localhost'
        const url = `http://${lanIP}:${info.httpPort}${path}?${channelParam}&socketPort=${info.socketPort}`
        return url
      } catch {
        const hostname = window.location.hostname || 'localhost'
        const params = new URLSearchParams(window.location.search)
        const socketPort = params.get('socketPort') || '3003'
        return `http://${hostname}:81${path}?${channelParam}&socketPort=${socketPort}`
      }
    } else {
      // Browser mode — use window.location.origin (or detect LAN IP via WebRTC
      // if on localhost, mirrors the admin-dashboard.tsx copyLink pattern).
      const socketPort = new URLSearchParams(window.location.search).get('socketPort') || '3003'
      let origin = window.location.origin
      const hostname = window.location.hostname
      if (hostname === 'localhost' || hostname === '127.0.0.1') {
        try {
          const pc = new RTCPeerConnection({ iceServers: [] })
          pc.createDataChannel('')
          const offer = await pc.createOffer()
          await pc.setLocalDescription(offer)
          const lanIP = await new Promise<string | null>((resolve) => {
            const timeout = setTimeout(() => { pc.close(); resolve(null) }, 3000)
            pc.onicecandidate = (e) => {
              if (!e.candidate) return
              const parts = e.candidate.candidate.split(' ')
              const ip = parts[4]
              if (ip && /^\d{1,3}\.\d{1,3}\.\d{1,3}\.\d{1,3}$/.test(ip) && !ip.startsWith('0.') && ip !== '0.0.0.0') {
                clearTimeout(timeout)
                pc.close()
                resolve(ip)
              }
            }
          })
          if (lanIP) {
            const port = window.location.port || '81'
            origin = `http://${lanIP}:${port}`
          }
        } catch {
          // WebRTC not available — keep localhost URL
        }
      }
      return `${origin}${path}?${channelParam}&socketPort=${socketPort}`
    }
  }, [lanInfo, myChannel])

  // Rebuild the URL whenever Live Mirror is toggled ON, channel changes, or
  // LAN info arrives (Electron IPC is async — lanInfo may load after the
  // initial toggle). Note: we don't clear mirrorUrl when liveMirror goes
  // false — the JSX condition `liveMirror && mirrorUrl` hides the input.
  useEffect(() => {
    if (!liveMirror) return
    let cancelled = false
    buildMirrorUrl().then((url) => {
      if (!cancelled) setMirrorUrl(url)
    })
    return () => { cancelled = true }
  }, [liveMirror, buildMirrorUrl])

  // Copy the mirror URL to clipboard with toast + visual "Copied ✓" feedback.
  const copyMirrorLink = useCallback(async () => {
    if (!mirrorUrl) return
    try {
      if (navigator.clipboard) {
        await navigator.clipboard.writeText(mirrorUrl)
      } else {
        const textarea = document.createElement('textarea')
        textarea.value = mirrorUrl
        document.body.appendChild(textarea)
        textarea.select()
        document.execCommand('copy')
        document.body.removeChild(textarea)
      }
      setMirrorCopied(true)
      setTimeout(() => setMirrorCopied(false), 2000)
      toast({
        title: 'Link Live Mirror disalin!',
        description: `Salurkan ke perangkat peserta — ${mirrorUrl}`,
      })
    } catch {
      toast({
        title: 'Gagal menyalin',
        description: 'Tidak dapat menyalin link. Salin manual dari kolom URL.',
        variant: 'destructive',
      })
    }
  }, [mirrorUrl, toast])

  // ── Open Live Mirror on the external display (projector via HDMI) ──────
  // Calls the Electron IPC handler that creates a separate BrowserWindow on
  // the external display + loads the /mirror URL via localhost (no network
  // latency → smooth, no WiFi streaming jank).
  //
  // User setup:
  //   1. Connect projector via HDMI cable to the laptop.
  //   2. Windows + P → "Extend" (NOT Duplicate — Duplicate shows the full
  //      Operator panel on the projector).
  //   3. Click this button → Electron opens the mirror window on the
  //      projector, fullscreen, frameless.
  //
  // In browser mode (non-Electron), the button is hidden — there's no
  // Electron IPC to open a BrowserWindow. The user would use the URL
  // input + Copy button + manually open in a browser on the projector
  // laptop.
  const isElectronRuntime = typeof window !== 'undefined' && (window as any).saatirilAPI?.isElectron === true
  // Tracks whether the mirror projector BrowserWindow is open → use the
  // IPC fast path (Blob directly, no base64/socket.io) for smooth frames.
  const [useIpcForMirror, setUseIpcForMirror] = useState(false)
  const useIpcForMirrorRef = useRef(false)
  useEffect(() => { useIpcForMirrorRef.current = useIpcForMirror }, [useIpcForMirror])

  // Poll every 2s to check if the mirror window is open. If yes, use IPC.
  // If no (window closed), fall back to socket.io. This auto-detects when
  // the user clicks 'Buka di Projector' (window opens → IPC) or closes the
  // window (window closes → socket.io).
  useEffect(() => {
    if (!isElectronRuntime) return
    const api = (window as any).saatirilAPI
    if (!api?.isMirrorWindowOpen) return
    const check = async () => {
      try {
        const open = await api.isMirrorWindowOpen()
        setUseIpcForMirror(!!open)
      } catch {}
    }
    check() // immediate check on mount
    const interval = setInterval(check, 2000)
    return () => clearInterval(interval)
  }, [isElectronRuntime])
  const [projectorOpening, setProjectorOpening] = useState(false)
  const handleOpenOnProjector = useCallback(async () => {
    const api = (window as any).saatirilAPI
    if (!api?.isElectron || !api.openMirrorOnProjector) {
      toast({
        title: 'Tidak tersedia',
        description: 'Buka di Projector hanya tersedia di aplikasi Electron (portable.exe). Untuk browser, gunakan tombol Copy + buka URL di browser lain di laptop/projector.',
        variant: 'destructive',
      })
      return
    }
    setProjectorOpening(true)
    try {
      const result = await api.openMirrorOnProjector(myChannel)
      if (result.success) {
        if (result.reason === 'ALREADY_OPEN') {
          toast({
            title: 'Mirror sudah terbuka di projector',
            description: `Ch.${myChannel} — window sudah ada di external display. Difokuskan.`,
          })
        } else {
          toast({
            title: '✓ Live Mirror dibuka di projector',
            description: `Ch.${myChannel} — tampilan kamera live + countdown sudah di external display (HDMI). Operator panel tetap di laptop ini.`,
          })
        }
      } else if (result.reason === 'NO_EXTERNAL_DISPLAY') {
        toast({
          title: '⚠ Tidak ada layar eksternal',
          description: 'Hubungkan projector via HDMI + set Windows ke mode Extend (Win+P → Extend), lalu klik tombol ini lagi.',
          variant: 'destructive',
        })
      } else {
        toast({
          title: 'Gagal membuka di projector',
          description: result.reason,
          variant: 'destructive',
        })
      }
    } catch (err: any) {
      toast({
        title: 'Error',
        description: err?.message || 'unknown',
        variant: 'destructive',
      })
    } finally {
      setProjectorOpening(false)
    }
  }, [myChannel, toast])

  // ── Close Projector handler ─────────────────────────────────────────────
  // Closes the mirror projector BrowserWindow via Electron IPC. Also used
  // by the auto-close useEffect (when project closes or component unmounts).
  const [projectorClosing, setProjectorClosing] = useState(false)
  const handleCloseProjector = useCallback(async () => {
    const api = (window as any).saatirilAPI
    if (!api?.isElectron || !api.closeMirrorProjector) return
    setProjectorClosing(true)
    try {
      await api.closeMirrorProjector()
      toast({
        title: 'Projector ditutup',
        description: `Window Live Mirror di external display sudah ditutup.`,
      })
    } catch (err: any) {
      // Silent fail — the window might already be closed.
    } finally {
      setProjectorClosing(false)
    }
  }, [toast])

  // ── Auto-close projector when project closes ────────────────────────────
  // When the user goes back to the home/project-setup screen (currentProject
  // becomes null), the operator panel keeps rendering (it shows "Memuat
  // proyek..."). But the projector window should close — otherwise it stays
  // open showing the last frame forever. This useEffect watches currentProject
  // + closes the projector window when the project closes.
  useEffect(() => {
    if (!currentProject) {
      const api = (window as any).saatirilAPI
      if (api?.isElectron && api.closeMirrorProjector) {
        api.closeMirrorProjector().catch(() => {})
      }
      // Also turn off Live Mirror — no point streaming frames when there's
      // no project + no camera target.
      if (liveMirrorRef.current) {
        setLiveMirror(false)
      }
    }
  }, [currentProject])

  // ── Auto-close projector on component unmount ───────────────────────────
  // Safety net: if the operator panel unmounts for any reason (e.g. user
  // switches role, app closes), close the projector window too.
  useEffect(() => {
    return () => {
      const api = (window as any).saatirilAPI
      if (api?.isElectron && api.closeMirrorProjector) {
        api.closeMirrorProjector().catch(() => {})
      }
    }
  }, [])

  // Palm trigger: when ON, showing an open palm to the camera triggers the
  // selected shutter mode (manual → instant photo, timer → starts countdown).
  // This is a hands-free trigger, NOT a shutter mode itself.
  const [palmTriggerEnabled, setPalmTriggerEnabled] = useState(false)
  // ── DSLR Hardware Shutter Detection (visual — adapted from ARAY) ──
  // Detects DSLR shutter press via USB capture card by analyzing brightness +
  // pixel change between consecutive video frames. No audio cable needed.
  const [dslrShutterEnabled, setDslrShutterEnabled] = useState(false)
  const [dslrShutterSensitivity, setDslrShutterSensitivity] = useState<'auto' | 'high' | 'medium' | 'low'>('auto')
  // ── Hot Folder mode (EOS Utility / Imaging Edge integration) ──
  // Watches a folder for new JPEG files from external camera software.
  // When a new photo appears → auto-import → frame → save with participant name → send to admin.
  const [hotFolderEnabled, setHotFolderEnabled] = useState(false)
  const [hotFolderPath, setHotFolderPath] = useState('')
  const [hotFolderLastFile, setHotFolderLastFile] = useState('') // last processed filename
  const [hotFolderStatus, setHotFolderStatus] = useState('') // status message
  const [eosLiveViewActive, setEosLiveViewActive] = useState(false) // camera software live view capture
  const eosLiveViewActiveRef = useRef(false)
  const [eosLiveViewMjpegUrl, setEosLiveViewMjpegUrl] = useState<string | null>(null)
  // The measured live display area of the captured window (the window's own
  // interface cut off), null = not measured yet (or the whole window is
  // live) → plain object-cover.
  const [eosCrop, setEosCrop] = useState<EosCrop>(null)
  const eosLiveImgRef = useRef<HTMLImageElement | null>(null)
  // Window picker: opened when no live view window could be started by
  // itself, or when the operator wants another window than the one shown.
  const [eosPicker, setEosPicker] = useState<{ open: boolean; hint: string }>({ open: false, hint: '' })
  const [eosPickerWindows, setEosPickerWindows] = useState<EosPickerWindow[] | null>(null)
  const [eosPickerError, setEosPickerError] = useState('')
  const [eosPickerBusy, setEosPickerBusy] = useState('')
  const [timerCountdown, setTimerCountdown] = useState<number>(0)
  const timerIntervalRef = useRef<ReturnType<typeof setInterval> | null>(null)
  const timerActiveRef = useRef(false)

  // ── AI auto-capture ──────────────────────────────────────────────────────
  const ai = useAIDetection()

  // ── Palm detection (selfie-style shutter) ────────────────────────────────
  const palm = usePalmDetection()

  // ── Refs ─────────────────────────────────────────────────────────────────
  const videoRef = useRef<HTMLVideoElement>(null)
  const canvasRef = useRef<HTMLCanvasElement>(null)
  const flashRef = useRef<HTMLDivElement>(null)
  const activeRowRef = useRef<HTMLDivElement>(null)
  const nextRowRef = useRef<HTMLDivElement>(null)
  const streamRef = useRef<MediaStream | null>(null)
  const selectedDeviceRef = useRef<string>('')
  // BUG #7 fix (audit Remote/Mirror batch 2): generation token so in-flight
  // startCamera can detect that the camera was released during getUserMedia's
  // await and bail out before assigning streamRef. Incremented each time the
  // camera effect starts; cleanup sets it to -1 to invalidate any in-flight
  // call.
  const cameraGenRef = useRef<number>(0)
  const frameImgRef = useRef<HTMLImageElement | null>(null)
  const cameraZoneRef = useRef<HTMLDivElement>(null)

  // ── Derived config ───────────────────────────────────────────────────────
  const config = currentProject?.config
  const aspectRatio = config?.ratio ? parseRatio(config.ratio) : 4 / 3
  const cssFilter = config?.preset ? PRESET_FILTERS[config.preset] ?? 'none' : 'none'
  const frameData = useMemo(() => {
    if (!config?.frame) return null
    if (config.frame !== '__FRAME_SAVED__') return config.frame
    // Frame was stripped for sync — try to restore from separate localStorage key.
    // This is a safety net: updateCurrentProject should have already restored it,
    // but in case of a race condition or localStorage timing issue, we try here too.
    try {
      const projectId = currentProject?.id
      if (projectId) {
        const saved = localStorage.getItem(`saatiril_frame_${projectId}`)
        if (saved) return saved
      }
    } catch {}
    return null
  }, [config?.frame, currentProject?.id])

  // ── Mirror config broadcast (filter + frame overlay) ────────────────────
  // Sends the project's CSS filter (e.g. grayscale for B&W) + frame overlay
  // data URL to the /mirror page so it can apply them via CSS (GPU-accelerated,
  // no per-frame CPU cost). This is the KEY to applying effects WITHOUT
  // lagging: the filter is applied once on the <img> element via
  // img.style.filter, then the browser's GPU handles it for every rendered
  // frame. The MIRROR_FRAME wire payload stays minimal (just the raw JPEG).
  //
  // IMPORTANT: This block MUST be after the `cssFilter` + `frameData`
  // declarations above (lines 662-677). Otherwise the deps array
  // `[cssFilter, frameData]` throws a TDZ error: "Cannot access 'e2' before
  // initialization" (e2 = minified cssFilter/frameData variable name).
  //
  // Sent when:
  // - liveMirror toggles ON (initial config send)
  // - cssFilter changes (e.g. operator switches project preset)
  // - frameData changes (e.g. operator loads a different frame)
  // - myChannel changes (rare, but covers the case)
  // - mirror client sends MIRROR_REQUEST (on its connect — gets the
  //   current config immediately)
  const sendMirrorConfig = useCallback(() => {
    if (!liveMirrorRef.current) return
    console.log('[SAATIRIL OP] sending MIRROR_CONFIG: cssFilter=', cssFilter, 'hasFrame=', !!frameData, 'deviceId=', selectedDeviceId, 'ch=', liveMirrorChannelRef.current)
    emitLocal('MIRROR_CONFIG', {
      cssFilter: cssFilter,
      frameData: frameData || null,
      // Native camera path: send the deviceId + aspectRatio + mirror so the
      // mirror window can call getUserMedia itself → native 30 FPS video
      // (no JPEG encoding/transfer). Chromium/Electron allows multiple
      // renderer processes to share the same camera.
      deviceId: selectedDeviceId || null,
      aspectRatio: aspectRatio,
      mirror: mirror,
      channel: liveMirrorChannelRef.current,
    })
  }, [cssFilter, frameData, selectedDeviceId, aspectRatio, mirror])

  // Watch config changes + emit MIRROR_CONFIG when they change (and
  // liveMirror is ON).
  useEffect(() => {
    if (!liveMirror) return
    sendMirrorConfig()
  }, [liveMirror, sendMirrorConfig])

  // Listen for MIRROR_REQUEST from mirror clients (sent on their connect)
  // → respond with the current MIRROR_CONFIG so they get the filter + frame
  // immediately, not just on the next config change.
  useEffect(() => {
    const handleMirrorRequest = (data: { channel?: number }) => {
      console.log('[SAATIRIL OP] received MIRROR_REQUEST:', data, 'my channel=', liveMirrorChannelRef.current)
      // Only respond to requests for OUR channel (the operator's channel).
      if (data.channel && data.channel !== liveMirrorChannelRef.current) return
      sendMirrorConfig()
    }
    onLocal('MIRROR_REQUEST', handleMirrorRequest)
    return () => { offLocal('MIRROR_REQUEST', handleMirrorRequest) }
  }, [sendMirrorConfig])

  // Periodic re-emit MIRROR_CONFIG every 10 seconds as a fallback — ensures
  // mirror clients always get the config within 10s of connecting, even if
  // they missed the initial MIRROR_REQUEST → MIRROR_CONFIG handshake (e.g.
  // socket reconnect, component mount timing). The cssFilter + frameData
  // are small enough (frameData is a base64 string, ~50-200KB) that sending
  // them every 10s is fine.
  useEffect(() => {
    if (!liveMirror) return
    const interval = setInterval(() => {
      sendMirrorConfig()
    }, 10000)
    return () => clearInterval(interval)
  }, [liveMirror, sendMirrorConfig])

  // ── Resize Observer: calculate camera dimensions ─────────────────────────
  useEffect(() => {
    const zone = cameraZoneRef.current
    if (!zone) return

    const updateSize = () => {
      const rect = zone.getBoundingClientRect()
      const padding = isMobile ? 8 : 16
      const availW = rect.width - padding
      const availH = rect.height - padding
      if (availW > 0 && availH > 0) {
        setCameraDims(fitAspectRatio(availW, availH, aspectRatio))
      }
    }

    updateSize()
    const observer = new ResizeObserver(updateSize)
    observer.observe(zone)
    return () => observer.disconnect()
  }, [aspectRatio, isMobile, hasProject])

  // ── Preload frame image ──────────────────────────────────────────────────
  useEffect(() => {
    if (frameData) {
      const img = new Image()
      img.crossOrigin = 'anonymous'
      img.onload = () => { frameImgRef.current = img }
      img.onerror = () => { frameImgRef.current = null }
      img.src = frameData
    } else {
      frameImgRef.current = null
    }
  }, [frameData])

  // ── Derived data ─────────────────────────────────────────────────────────
  const mode = currentProject?.config.mode ?? 'single'
  const photoshoot = isPhotoshootMode(mode)
  const dualPhotoshoot = isDualPhotoshootMode(mode)

  // AI mode is only allowed in single/dual mode
  const aiAllowed = mode === 'single' || mode === 'dual'

  // Compute effective shutter mode — if AI is selected but not allowed, fallback to manual
  const effectiveShutterMode: ShutterMode = (shutterMode === 'ai' && !aiAllowed) ? 'manual' : shutterMode

  const channelStudents = useMemo<Student[]>(() => {
    if (!currentProject) return []
    if (photoshoot) {
      // In photoshoot modes, show all students
      return currentProject.database
    }
    return currentProject.database.filter((s) => s.assignedChannel === myChannel)
  }, [currentProject, myChannel, photoshoot])

  // ── Operator queue: derived from database + MC_CALL buffer ──────────────────
  const opQueue = useMemo<Student[]>(() => {
    if (!currentProject) return []
    const alreadyPhotographed = new Set(
      currentProject.photoHistory
        .filter((h) => h.channel === myChannel)
        .map((h) => h.student.id)
    )
    const doneIds = new Set(
      currentProject.database.filter((s) => s.status === 'done').map((s) => s.id)
    )
    const dbQueueIds = new Set<string>()
    // dbItems: students to photograph = 'sent' (photoshoot) OR 'active_N'
    // (wisuda). Works in BOTH modes so the operator recovers the queue after
    // close+reopen regardless of mode. Previously dbItems filtered ONLY for
    // 'sent' (photoshoot) AND had a !photoshoot early-return → in wisuda mode
    // (where students are 'active_N') the queue was ALWAYS empty after reopen,
    // even though the DB had the active students (PROSES count was correct).
    // 'sent'/'active_N' = NOT yet photographed (photographed = 'done' = excluded
    // via doneIds).
    //
    // BUG #1 (audit-electron-side): we ALSO exclude students whose id already
    // appears in the CURRENT-CHANNEL photoHistory (`alreadyPhotographed`). This
    // prevents a fast-clicking operator from re-capturing a photoshoot student
    // before the admin's SYNC_DB (which flips status to 'done') arrives, which
    // previously created unintended v2 retake files on disk without the MC's
    // explicit reset+resend flow. The historical stale-photoHistory exclusion
    // bug (commit f96e64f) was a CROSS-CHANNEL problem; `alreadyPhotographed`
    // here is built from CURRENT-channel entries only (line 828), so this is
    // safe. In wisuda mode this is a no-op (those students are already 'done'
    // and excluded via doneIds).
    const dbItems = currentProject.database.filter(
      (s) =>
        (s.status === 'sent' || isActiveStatus(s.status)) &&
        !doneIds.has(s.id) &&
        !alreadyPhotographed.has(s.id)
    )
    dbItems.forEach((s) => dbQueueIds.add(s.id))
    const bufferItems = mcCallBuffer.filter(
      (s) => !dbQueueIds.has(s.id) && !doneIds.has(s.id) && !alreadyPhotographed.has(s.id)
    )
    return [...dbItems, ...bufferItems]
  }, [currentProject, myChannel, mcCallBuffer])

  const opSearchResults = useMemo<Student[]>(() => {
    if (!opSearchQuery.trim()) return opQueue
    const q = opSearchQuery.toLowerCase().trim()
    return opQueue.filter(
      (s) => s.nim.toLowerCase().includes(q) || s.nama.toLowerCase().includes(q)
    )
  }, [opSearchQuery, opQueue])

  const currentlyActive = useMemo<Student | null>(() => {
    if (photoshoot) {
      return opCurrentTarget
    }
    const targetStatus: StudentStatus = `active_${myChannel}`
    return channelStudents.find((s) => s.status === targetStatus) ?? null
  }, [channelStudents, myChannel, photoshoot, opCurrentTarget])

  const nextPending = useMemo<Student | null>(() => {
    return channelStudents.find((s) => s.status === 'pending') ?? null
  }, [channelStudents])

  const remainingCount = useMemo<number>(() => {
    return channelStudents.filter((s) => s.status === 'pending').length
  }, [channelStudents])

  // 4 stat pills (mirrors MC panel): ANTREAN / PROSES / SELESAI / TOTAL —
  // per-channel counts so operator + MC + admin all see the same 4 categories
  // (sinkron + simultan). ANTREAN=pending, PROSES=sent+active, SELESAI=done.
  const opAntreanCount = remainingCount
  const opProsesCount = useMemo<number>(() => {
    return channelStudents.filter((s) => s.status === 'sent' || s.status.startsWith('active_')).length
  }, [channelStudents])
  const opSelesaiCount = useMemo<number>(() => {
    return channelStudents.filter((s) => s.status === 'done').length
  }, [channelStudents])
  const opTotalCount = channelStudents.length

  const hasActiveTarget = opCurrentTarget !== null && !!opCurrentTarget.id && (opCurrentTarget.nama !== undefined || opCurrentTarget.nim !== undefined)

  const capturePhase = useMemo<CapturePhase>(() => {
    if (sending) return 'sending'
    if (!hasActiveTarget) return 'standby'
    if (photoshoot) {
      if (opCapturedPhotos.length === 0) return 'ready-1'
      return 'sending'
    }
    if (opCapturedPhotos.length === 0) return 'ready-1'
    if (opCapturedPhotos.length === 1) return 'ready-2'
    return 'standby'
  }, [sending, hasActiveTarget, opCapturedPhotos.length, photoshoot])

  // ── Auto-scroll refs ─────────────────────────────────────────────────────
  useEffect(() => {
    const target = activeRowRef.current ?? nextRowRef.current
    if (target) target.scrollIntoView({ behavior: 'smooth', block: 'start' })
  }, [currentlyActive, nextPending])

  // ── Camera: enumerate devices ────────────────────────────────────────────
  const enumerateVideoDevices = useCallback(async () => {
    if (typeof navigator === 'undefined' || !navigator.mediaDevices) return
    try {
      const devices = await navigator.mediaDevices.enumerateDevices()
      const videoInputs = devices
        .filter((d) => d.kind === 'videoinput')
        .map((d) => ({
          deviceId: d.deviceId,
          label: d.label || `Kamera ${d.deviceId.slice(0, 6)}`,
        }))
      setVideoDevices(videoInputs)
      if (videoInputs.length > 0 && !selectedDeviceRef.current) {
        // ── Per-channel camera selection ──────────────────────────────────
        // Dual photo mode: 2 cameras on the admin laptop (via USB capture
        // cards / HDMI capture). Each Operator App (channel 1 + channel 2)
        // must use a DIFFERENT camera, or the second one gets
        // NotReadableError (camera already held by the first).
        // Strategy:
        //   1. Read the per-channel stored choice (persists across relaunch).
        //   2. Validate it still exists in the enumerated device list (USB
        //      deviceIds can change across replugs).
        //   3. If no valid stored choice, AUTO-DISTRIBUTE by channel index:
        //      channel N → camera index (N-1). So channel 1 → camera 0,
        //      channel 2 → camera 1, etc. Fall back to camera 0 if the index
        //      is out of range. This means the 2 Operator Apps grab DIFFERENT
        //      cameras on first launch — no conflict, no manual setup.
        const STORAGE_KEY = `saatiril_op_camera_ch_${myChannel}`
        let chosenDeviceId = ''
        try {
          chosenDeviceId = localStorage.getItem(STORAGE_KEY) || ''
        } catch { /* localStorage may be unavailable */ }
        const storedStillExists = chosenDeviceId
          ? videoInputs.some((d) => d.deviceId === chosenDeviceId)
          : false
        if (!storedStillExists) {
          const idx = Math.max(0, (myChannel - 1))
          chosenDeviceId = videoInputs[idx]?.deviceId ?? videoInputs[0].deviceId
        }
        setSelectedDeviceId(chosenDeviceId)
        selectedDeviceRef.current = chosenDeviceId
      }
    } catch (err) {
      console.error('[SAATIRIL OP] Failed to enumerate devices:', err)
    }
  }, [myChannel])

  // ── Persist the selected camera per-channel ──────────────────────────────
  // When the user picks a different camera via the dropdown (or when the
  // auto-distribution above sets one), persist it to localStorage under a
  // per-channel key. So channel 1's choice + channel 2's choice are stored
  // independently, and both stick across relaunches. On the next launch,
  // enumerateVideoDevices reads this back so the 2 Operator Apps keep their
  // distinct cameras without re-auto-distributing.
  useEffect(() => {
    if (!selectedDeviceId || !myChannel) return
    try {
      localStorage.setItem(`saatiril_op_camera_ch_${myChannel}`, selectedDeviceId)
    } catch { /* localStorage may be unavailable */ }
  }, [selectedDeviceId, myChannel])

  // ── Camera: start stream ─────────────────────────────────────────────────
  // BUG #7 fix (audit Remote/Mirror batch 2): startCamera now accepts an
  // optional generation token (gen). After the await getUserMedia, we check
  // cameraGenRef.current — if it doesn't match gen, the camera was released
  // during the await (cleanup ran, or a newer startCamera superseded us) so
  // we stop the new stream immediately + bail out without touching streamRef.
  // This prevents the in-flight getUserMedia from re-grabbing the camera
  // after cleanup explicitly released it.
  const startCamera = useCallback(
    async (deviceId?: string, gen?: number) => {
      // ── EOS Live View guard: if EOS Utility window capture is active,
      // do NOT start the webcam. The EOS stream is already attached to
      // <video>. This guard is at the FUNCTION level — prevents ALL
      // callers (effects, callbacks, etc.) from overriding the EOS stream.
      if (eosLiveViewActiveRef.current) {
        console.log('[Camera] Skipping startCamera — EOS Live View is active')
        return
      }
      if (typeof navigator === 'undefined' || !navigator.mediaDevices) {
        setCameraAvailable(false)
        return
      }
      if (streamRef.current) {
        streamRef.current.getTracks().forEach((t) => t.stop())
        streamRef.current = null
      }

      let constraints: MediaStreamConstraints
      if (deviceId) {
        constraints = {
          video: { deviceId: { exact: deviceId }, width: { ideal: 1920 }, height: { ideal: 1080 } },
          audio: false,
        }
      } else if (isMobile) {
        constraints = {
          video: { facingMode: 'environment', width: { ideal: 1920 }, height: { ideal: 1080 } },
          audio: false,
        }
      } else {
        constraints = {
          video: { width: { ideal: 1920 }, height: { ideal: 1080 } },
          audio: false,
        }
      }

      try {
        const stream = await navigator.mediaDevices.getUserMedia(constraints)
        // BUG #7 fix: if the camera was released during the await (cleanup
        // ran + cameraGenRef set to -1, or a newer startCamera superseded
        // us with a different gen), stop the new stream immediately and bail
        // out without touching streamRef — the cleanup already released the
        // previous stream and we must NOT re-grab the camera.
        if (gen !== undefined && cameraGenRef.current !== gen) {
          stream.getTracks().forEach((t) => t.stop())
          return
        }
        streamRef.current = stream
        setCameraAvailable(true)
        if (videoRef.current) videoRef.current.srcObject = stream
        await enumerateVideoDevices()
      } catch (err) {
        console.error('[SAATIRIL OP] Camera access failed:', err)
        // Fallback: retry with looser constraints. Helps capture cards (Elgato
        // Cam Link, Blackmagic, AverMedia, etc.) that may not support the ideal
        // 1920x1080 constraint, professional cameras via capture card that
        // output at non-standard resolutions/frame rates, and mobile devices
        // where facingMode fails. Without this fallback, a capture card that
        // can't do 1080p-ideal would show 'camera not available' even though
        // it can stream at its native resolution.
        try {
          let fallbackConstraints: MediaStreamConstraints
          if (deviceId) {
            // Desktop / capture card: retry with JUST the deviceId (drop the
            // resolution constraint so the card streams at its native resolution).
            fallbackConstraints = { video: { deviceId: { exact: deviceId } }, audio: false }
          } else if (isMobile) {
            // Mobile: retry without facingMode (some phones reject 'environment').
            fallbackConstraints = { video: { width: { ideal: 1920 }, height: { ideal: 1080 } }, audio: false }
          } else {
            // Desktop default (no device selected): retry with the most permissive.
            fallbackConstraints = { video: true, audio: false }
          }
          const stream = await navigator.mediaDevices.getUserMedia(fallbackConstraints)
          // BUG #7 fix: same generation check after the fallback await.
          if (gen !== undefined && cameraGenRef.current !== gen) {
            stream.getTracks().forEach((t) => t.stop())
            return
          }
          streamRef.current = stream
          setCameraAvailable(true)
          if (videoRef.current) videoRef.current.srcObject = stream
          await enumerateVideoDevices()
          console.log('[SAATIRIL OP] Camera fallback succeeded (looser constraints)')
        } catch (fallbackErr) {
          console.error('[SAATIRIL OP] Camera fallback also failed:', fallbackErr)
          setCameraAvailable(false)
        }
      }
    },
    [enumerateVideoDevices, isMobile],
  )

  useEffect(() => {
    // Gate the camera on cameraActive: when the admin's OperatorPanel is hidden
    // (admin on Admin/MC tab), release the camera so the Operator Electron App
    // (if running on the same laptop) can use it. When cameraActive becomes
    // true (admin switches to Live/Operator view), re-start the camera.
    //
    // BUG #7 fix (audit Remote/Mirror batch 2): previously used
    //   queueMicrotask(() => void startCamera())
    // but the microtask could fire AFTER cleanup ran (if cameraActive flipped
    // back to false, or React StrictMode double-invoked the effect), causing
    // startCamera() to re-acquire the camera we just released — visible as a
    // brief camera grab on the operator Electron app or a "camera in use"
    // error. Now we call startCamera directly + use a generation token
    // (cameraGenRef) so any in-flight getUserMedia can detect that the camera
    // was released during the await and bail out before touching streamRef.
    if (!cameraActive) return
    // Skip webcam startCamera if EOS Live View is active — the EOS Utility
    // live view is shown by the <img> (FFmpeg MJPEG stream from the main
    // process) and the webcam stays off, free for the Operator Electron App.
    // eosLiveViewActive is a dependency on purpose: when the EOS live view
    // stops, this effect re-runs and the webcam starts again.
    if (eosLiveViewActiveRef.current) return
    const gen = ++cameraGenRef.current
    void startCamera(undefined, gen)
    return () => {
      // Invalidate this generation so any in-flight startCamera aborts.
      cameraGenRef.current = -1
      // streamRef only ever holds a webcam stream (the EOS live view is an
      // <img>, not a MediaStream), so it is always safe to release here.
      if (streamRef.current) {
        streamRef.current.getTracks().forEach((t) => t.stop())
        streamRef.current = null
      }
    }
  }, [startCamera, cameraActive, eosLiveViewActive])

  useEffect(() => {
    // Re-attach the EXISTING camera stream to the <video> element when the
    // project loads (the <video> wasn't rendered while !currentProject — the
    // 'Belum ada proyek aktif' screen showed instead, so videoRef.current was
    // null + the stream couldn't attach on the initial startCamera). When the
    // project loads, hasProject flips false→true → the <video> renders → this
    // effect re-attaches the existing stream (NO stop/re-obtain — that raced on
    // Windows + caused 'NO CAMERA SIGNAL'). This is why wisuda camera showed
    // black: the operator started before the project loaded → stream obtained
    // but unattached → video element rendered later but the camera useEffect
    // didn't re-run → stream stayed unattached. In photoshoot the project was
    // often already loaded (localStorage) so the <video> rendered immediately.
    if (streamRef.current && videoRef.current) {
      videoRef.current.srcObject = streamRef.current
    }
  }, [hasProject])

  useEffect(() => {
    // Gate on cameraActive too — otherwise selecting/changing a device while the
    // admin's OperatorPanel is hidden (admin on Admin/MC tab, cameraActive=false)
    // would call startCamera(selectedDeviceId) and GRAB the camera even though
    // the admin isn't viewing the Operator → the Operator Electron App (if
    // running on the same laptop) can't activate its camera (NotReadableError).
    // This was the root cause of the dual-photoshoot camera conflict: device
    // selections triggered by the channel selector / device list bypassed the
    // cameraActive gate. Now the camera only starts when cameraActive is true.
    //
    // BUG #7 fix (audit Remote/Mirror batch 2): drop queueMicrotask + use the
    // generation token so a stale device-change doesn't grab the camera after
    // a newer selection (or a cameraActive=false cleanup) invalidated it.
    if (cameraActive && selectedDeviceId && selectedDeviceRef.current !== selectedDeviceId) {
      // Skip webcam startCamera if EOS Live View is active — the EOS Utility
      // window capture is already providing the video stream.
      if (eosLiveViewActiveRef.current) {
        selectedDeviceRef.current = selectedDeviceId // mark as handled
        return
      }
      selectedDeviceRef.current = selectedDeviceId
      const gen = ++cameraGenRef.current
      void startCamera(selectedDeviceId, gen)
    }
  }, [selectedDeviceId, startCamera, cameraActive])

  useEffect(() => {
    if (typeof navigator === 'undefined' || !navigator.mediaDevices) return
    const handler = () => enumerateVideoDevices()
    navigator.mediaDevices.addEventListener('devicechange', handler)
    return () => { navigator.mediaDevices.removeEventListener('devicechange', handler) }
  }, [enumerateVideoDevices])

  // ── Switch camera (mobile: toggle front/rear) ────────────────────────────
  const handleSwitchCamera = useCallback(async () => {
    if (videoDevices.length < 2) return
    const currentIdx = videoDevices.findIndex((d) => d.deviceId === selectedDeviceId)
    const nextIdx = (currentIdx + 1) % videoDevices.length
    const nextDeviceId = videoDevices[nextIdx].deviceId
    setSelectedDeviceId(nextDeviceId)
    selectedDeviceRef.current = nextDeviceId
  }, [videoDevices, selectedDeviceId])

  // ── Refs for stable handlers ─────────────────────────────────────────────
  const myChannelRef = useRef(myChannel)
  const currentProjectRef = useRef(currentProject)
  useEffect(() => { myChannelRef.current = myChannel }, [myChannel])
  useEffect(() => { currentProjectRef.current = currentProject }, [currentProject])

  // ── State recovery (non-photoshoot only) ────────────────────────────────
  useEffect(() => {
    if (!currentProject || photoshoot) return
    const activeStudent = currentProject.database.find((s) => {
      return s.assignedChannel === myChannel && isActiveStatus(s.status)
    })
    if (activeStudent) {
      setOpCurrentTarget(activeStudent)
    } else if (opCurrentTarget && !isActiveStatus(opCurrentTarget.status)) {
      setOpCurrentTarget(null)
    }
  }, [currentProject, myChannel, setOpCurrentTarget, photoshoot])

  // ── Socket: MC_CALL ─────────────────────────────────────────────────────
  useEffect(() => {
    const handleMcCall = (data: McCallData) => {
      // In photoshoot mode: accept MC_CALL from ANY channel (both operators see it)
      // In non-photoshoot mode: only accept MC_CALL for our channel
      if (!photoshoot && data.channel !== myChannelRef.current) return
      // CRITICAL FIX v15: Use data.student.status when the sender has set it.
      // v8 mc.html sends student WITH status='sent' (photoshoot) or 'active_channel' (wisuda).
      // Old code hardcoded 'active_channel' which OVERWROTE 'sent' in photoshoot mode.
      // Now: use whatever status the MC sent, fallback to 'active_channel' for old stable MC.
      const studentStatus = (data.student.status && data.student.status !== 'pending')
        ? data.student.status
        : `active_${data.channel}` as StudentStatus
      const correctedStudent = { ...data.student, status: studentStatus }
      console.log('[SAATIRIL OP] MC_CALL received:', data.student.nama, 'status:', correctedStudent.status, 'Ch.', data.channel)
      if (photoshoot) {
        // REPLACE any existing buffer entry for this student instead of
        // dedup-skipping. This ensures a RE-SEND (after reset/retake) updates
        // the buffer with fresh data instead of being silently dropped.
        setMcCallBuffer((prev) => {
          const without = prev.filter((s) => s.id !== data.student.id)
          return [...without, correctedStudent]
        })
      } else {
        setOpCurrentTarget(correctedStudent)
      }
    }
    onLocal('MC_CALL', handleMcCall)
    return () => { offLocal('MC_CALL', handleMcCall) }
  }, [setOpCurrentTarget, photoshoot])

  // ── Socket: STUDENT_RESET — explicit reset/retake signal from MC ────────
  // This bypasses the normal SYNC_DB merge (which blocks status regression:
  // pending priority 0 < sent/done) so the operator can fully clear a student
  // for retake: drop from mcCallBuffer, clear active target, remove the
  // photoHistory entry on this channel, and set status to 'pending' locally.
  useEffect(() => {
    const handleStudentReset = (data: { studentId: string; channel: number }) => {
      // In photoshoot mode: accept from any channel (matching APK behavior)
      // In non-photoshoot mode: only accept for our channel
      if (!photoshoot && data.channel !== myChannelRef.current) return
      console.log('[SAATIRIL OP] STUDENT_RESET received — clearing for retake:', data.studentId, 'Ch.', data.channel)

      // 1. Drop from mcCallBuffer
      setMcCallBuffer((prev) => prev.filter((s) => s.id !== data.studentId))

      // 2. Clear active target if it matches
      // Clear active target if it matches — read current (per-channel) + set.
      // (Was a functional updater `setOpCurrentTarget((cur) => ...)` which the
      // store action doesn't support — now reads fresh from getState + sets.)
      const _cur = useSaatirilStore.getState().opCurrentTargets[myChannelRef.current] ?? null
      setOpCurrentTarget(_cur?.id === data.studentId ? null : _cur)

      // 3. Remove this channel's photoHistory entry + reset status locally
      //    (bypasses mergeDatabases priority which would otherwise ignore the
      //    'pending' regression coming via SYNC_DB).
      //    IMPORTANT: read via useSaatirilStore.getState() (synchronous, latest)
      //    instead of currentProjectRef.current (stale ref updated only after
      //    render). This prevents a race where SYNC_DB arrives right after
      //    STUDENT_RESET and sees the OLD photoHistory — which would re-add
      //    the cleared entry via preservePhotoHistoryOnSync.
      const proj = useSaatirilStore.getState().currentProject
      if (proj) {
        const cleanedHistory = proj.photoHistory.filter(
          (h) => !(h.student.id === data.studentId && h.channel === myChannelRef.current),
        )
        const cleanedDb = proj.database.map((s) =>
          s.id === data.studentId ? { ...s, status: 'pending' as StudentStatus } : s,
        )
        updateCurrentProject({ ...proj, database: cleanedDb, photoHistory: cleanedHistory })
      }
    }
    onLocal('STUDENT_RESET', handleStudentReset)
    return () => { offLocal('STUDENT_RESET', handleStudentReset) }
  }, [setOpCurrentTarget, updateCurrentProject])

  // ── Socket: SYNC_DB ─────────────────────────────────────────────────────
  useEffect(() => {
    const handleSyncDb = (data: SyncDbData) => {
      // Read latest state synchronously (avoids stale currentProjectRef race
      // when SYNC_DB arrives immediately after STUDENT_RESET / other updates).
      const proj = useSaatirilStore.getState().currentProject
      if (!proj) {
        // No existing project — accept incoming directly (first connect)
        updateCurrentProject(data.project)
        console.log('[SAATIRIL OP] SYNC_DB: accepted new project (no existing):', data.project.name)
        // Check for active student in wisuda mode
        if (!isPhotoshootMode(data.project.config.mode)) {
          const ch = myChannelRef.current
          const activeStudent = data.project.database.find((s) => s.assignedChannel === ch && isActiveStatus(s.status))
          if (activeStudent) setOpCurrentTarget(activeStudent)
        }
        return
      }
      const mergedDb = mergeDatabases(proj.database, data.project.database)
      const mergedConfig = preserveFrameOnSync(data.project.config, proj.config)
      const mergedPhotoHistory = preservePhotoHistoryOnSync(
        data.project.photoHistory ?? [],
        proj.photoHistory,
      )
      // Merge captureVersions (MAX per key) so retake version numbers never
      // regress across clients. The operator who just captured has the
      // highest version; other clients adopt it via this merge.
      const mergedVersions = mergeCaptureVersions(
        proj.captureVersions,
        (data.project as any).captureVersions,
      )
      updateCurrentProject({ ...proj, database: mergedDb, photoHistory: mergedPhotoHistory, config: mergedConfig, captureVersions: mergedVersions })

      if (!isPhotoshootMode(data.project.config.mode)) {
        const ch = myChannelRef.current
        const activeStudent = data.project.database.find((s: Student) => {
          return s.assignedChannel === ch && isActiveStatus(s.status)
        })
        if (activeStudent) setOpCurrentTarget(activeStudent)
      }

      const doneIds = new Set(
        data.project.database.filter((s: Student) => s.status === 'done').map((s: Student) => s.id)
      )
      if (doneIds.size > 0) {
        setMcCallBuffer((prev) => prev.filter((s) => !doneIds.has(s.id)))
      }

      // Dual-photoshoot: when EITHER camera takes a photo, the participant is
      // considered done. If our current target is now 'done' (because the OTHER
      // operator took the photo), clear our target + captured photos so we don't
      // take a redundant photo. This realizes the "1 camera is enough" rule.
      const curTarget = useSaatirilStore.getState().opCurrentTargets[myChannelRef.current] ?? null
      if (curTarget && doneIds.has(curTarget.id)) {
        console.log('[SAATIRIL OP] SYNC_DB: current target is now done — clearing (other operator finished):', curTarget.nama)
        resetOpState()
      }
    }
    onLocal('SYNC_DB', handleSyncDb)
    return () => { offLocal('SYNC_DB', handleSyncDb) }
  }, [setOpCurrentTarget, resetOpState, updateCurrentProject])

  // ── Live Mirror: stream video frames at ~10 FPS to the /mirror page ────
  // Captures a JPEG frame from the local <video> element via a small canvas
  // (640px wide, aspect-correct height) and emits lan-message MIRROR_FRAME
  // on this channel. The /mirror page (opened on a separate device or 2nd
  // monitor) renders the frame fullscreen. Stops when the operator disables
  // the toggle or the camera goes inactive — cleanup runs on unmount too.
  // MIRROR_COUNTDOWN is emitted from a separate useEffect watching
  // effectiveTimerCountdown; MIRROR_CAPTURE is emitted in finalizeCapture.
  useEffect(() => {
    if (!liveMirror || !cameraAvailable) {
      if (mirrorIntervalRef.current) {
        clearInterval(mirrorIntervalRef.current)
        mirrorIntervalRef.current = null
      }
      return
    }

    // ── Performance tuning ────────────────────────────────────────────────
    // 15 FPS target with IPC fast path (Electron + mirror window open) —
    // the Blob goes directly via IPC (structured clone, ~1ms), no base64
    // encoding, no socket.io, no JSON. The only per-frame cost is the
    // toBlob JPEG encoding (async, off-thread ~5-15ms). At 15 FPS
    // (67ms interval), the encoder has 50ms+ headroom → smooth.
    // Falls back to 10 FPS socket.io path (FileReader → base64) when no
    // mirror window is open (cross-device tablet/phone scenario).
    // Width 480 + quality 0.4 → JPEG ~15-25KB. At 15 FPS = ~225-375 KB/s.
    const MIRROR_FPS = 15
    const MIRROR_WIDTH = 480
    const MIRROR_QUALITY = 0.4

    // Reusable canvas (off-screen) — avoids GC churn at 10 FPS.
    const mirrorCanvas = document.createElement('canvas')
    const mirrorCtx = mirrorCanvas.getContext('2d')
    if (!mirrorCtx) return

    let emittedCount = 0
    let skippedCount = 0
    let processing = false  // true while a toBlob() is encoding — drop new ticks
    let lastCanvasKey = ''
    mirrorIntervalRef.current = setInterval(() => {
      // If the previous toBlob() is still in flight, skip this tick — we'd
      // just queue up another encode + pile memory pressure. The next tick
      // will pick up a fresh frame.
      if (processing) return

      const video = videoRef.current
      if (!video || video.readyState < 2 || video.videoWidth <= 0) {
        skippedCount++
        if (skippedCount === 30) {
          console.warn('[SAATIRIL OP] mirror: 30 frames skipped (video null/ not ready).', {
            videoExists: !!video,
            readyState: video?.readyState,
            videoWidth: video?.videoWidth,
          })
          skippedCount = 0
        }
        return
      }
      // Use the configured aspectRatio so the mirror view matches the
      // operator's capture aspect (no distortion). The canvas dimensions
      // only update when the aspect changes (avoids clearing every tick).
      const newW = MIRROR_WIDTH
      const newH = Math.max(1, Math.round(MIRROR_WIDTH / aspectRatio))
      const newKey = newW + 'x' + newH
      if (newKey !== lastCanvasKey) {
        mirrorCanvas.width = newW
        mirrorCanvas.height = newH
        lastCanvasKey = newKey
      }
      // Compute crop region from the video to match the configured aspect
      // ratio (center crop, same logic as handleCapture). This is just a
      // drawImage with computed sx/sy/sw/sh — NO extra CPU cost vs a
      // non-cropped drawImage. Necessary to avoid stretching/distortion.
      const videoWidth = video.videoWidth
      const videoHeight = video.videoHeight
      const videoRatio = videoWidth / videoHeight
      let sx = 0, sy = 0, sw = videoWidth, sh = videoHeight
      if (videoRatio > aspectRatio) {
        sw = videoHeight * aspectRatio
        sx = (videoWidth - sw) / 2
      } else {
        sh = videoWidth / aspectRatio
        sy = (videoHeight - sh) / 2
      }
      try {
        // RAW camera only — no ctx.filter, no frame overlay. This is the
        // "apa adanya" path: just drawImage the video frame to the canvas.
        // Filter + frame were removed because they added per-frame CPU
        // overhead that caused lagging on the projector.
        mirrorCtx.drawImage(video, sx, sy, sw, sh, 0, 0, mirrorCanvas.width, mirrorCanvas.height)
      } catch (err) {
        // Cross-origin tainted canvas (shouldn't happen with local getUserMedia
        // stream, but guard anyway so the interval doesn't crash silently).
        console.warn('[SAATIRIL OP] mirror frame draw failed:', err)
        return
      }
      // toBlob is ASYNC + non-blocking (unlike toDataURL which is sync).
      // The JPEG encoder runs off the main thread → no UI jank. Then we use
      // FileReader.readAsDataURL to convert the Blob to a base64 string
      // (also async + off-thread) before sending. The string path is the
      // SAME wire format that worked at commit 1df4732 — socket.io v4
      // binary Blob transfer had issues on the mirror side (black screen
      // regression), so we stick with the proven base64 string approach
      // but keep the perf wins from async encoding + lower res/quality.
      processing = true
      mirrorCanvas.toBlob((blob) => {
        if (!blob) {
          processing = false
          return
        }
        // If toggle went OFF mid-encode, skip emitting.
        if (!liveMirrorRef.current) {
          processing = false
          return
        }

        // ── IPC FAST PATH (Electron + mirror window open) ──────────────
        // Send the Blob directly to the mirror projector BrowserWindow
        // via IPC (structured clone). No base64 encoding, no JSON
        // serialization, no socket.io wire transfer. Much faster →
        // smooth on the projector.
        //
        // IMPORTANT: This is a BONUS fast path, NOT a replacement for
        // socket.io. We ALWAYS also send via socket.io (below) as a
        // backup. If IPC fails for any reason (Blob not structured-cloned
        // correctly, mirror window preload issue, etc.), the socket.io
        // path ensures the mirror still gets frames. Without the socket.io
        // backup, an IPC failure → permanent black screen (which is what
        // the user experienced at commit 07a1ce5).
        let ipcSent = false
        if (useIpcForMirrorRef.current) {
          const api = (window as any).saatirilAPI
          if (api?.sendMirrorFrame) {
            try {
              api.sendMirrorFrame(blob)
              ipcSent = true
            } catch (err) {
              console.warn('[SAATIRIL OP] IPC sendMirrorFrame failed, falling back to socket.io only:', err)
            }
          }
        }

        // ── SOCKET.IO PATH (always — backup + cross-device) ─────────────
        // Convert blob → data URL string off-thread via FileReader. This
        // is the base64 encoding step — by doing it via FileReader we
        // keep the main thread responsive. ALWAYS run this path (even
        // when IPC was sent) so the mirror has a backup if IPC fails.
        const reader = new FileReader()
        reader.onload = () => {
          processing = false
          const dataUrl = reader.result
          if (typeof dataUrl !== 'string') return
          if (!liveMirrorRef.current) return
          emitLocal('MIRROR_FRAME', { frame: dataUrl, channel: liveMirrorChannelRef.current })
          emittedCount++
          if (emittedCount === 30) {
            const sk = getSocket()
            console.log('[SAATIRIL OP] mirror: 30 frames emitted (ch' + liveMirrorChannelRef.current + ').',
              'ipc=' + (ipcSent ? 'yes' : 'no'),
              'frame size=', Math.round(dataUrl.length / 1024) + 'KB',
              'socket.connected=', sk?.connected ?? false,
              'socket.id=', sk?.id ?? 'null')
            emittedCount = 0
          }
        }
        reader.onerror = () => {
          processing = false
          console.warn('[SAATIRIL OP] mirror FileReader failed')
        }
        reader.readAsDataURL(blob)
      }, 'image/jpeg', MIRROR_QUALITY)
    }, 1000 / MIRROR_FPS)

    return () => {
      if (mirrorIntervalRef.current) {
        clearInterval(mirrorIntervalRef.current)
        mirrorIntervalRef.current = null
      }
    }
  }, [liveMirror, cameraAvailable, aspectRatio])

  // ── Finalize capture ────────────────────────────────────────────────────
  // OPTIMIZED: Removed 400ms of unnecessary delays, added STUDENT_DONE lightweight
  // event for immediate MC unblocking, and SYNC_DB now strips photos (tiny payload).
  const finalizeCapture = useCallback(
    (canvas: HTMLCanvasElement) => {
      setFlashVisible(true)
      setTimeout(() => setFlashVisible(false), 200)

      const dataUrl = canvas.toDataURL('image/jpeg', CAPTURE_JPEG_QUALITY)
      addOpCapturedPhoto(dataUrl)

      // Live Mirror: emit MIRROR_CAPTURE so the /mirror page does a white
      // flash overlay (matches the operator's local flash timing).
      if (liveMirrorRef.current) {
        emitLocal('MIRROR_CAPTURE', { channel: liveMirrorChannelRef.current })
      }

      const currentPhotos = useSaatirilStore.getState().opCapturedPhotosByChannel[myChannel] ?? []
      const currentTarget = useSaatirilStore.getState().opCurrentTargets[myChannel] ?? null
      const photoCount = currentPhotos.length
      const currentMode = useSaatirilStore.getState().currentProject?.config.mode ?? 'single'
      const isPhotoshoot = isPhotoshootMode(currentMode)

      console.log('[SAATIRIL OP] finalizeCapture: photoCount =', photoCount, 'mode =', currentMode)

      // Helper: update local photoHistory + captureVersions, emit lightweight SYNC_DB.
      // `newVersions` is the updated captureVersions map (with the just-captured
      // student+channel incremented) so version numbers persist across resets.
      const finishCapture = (
        student: Student,
        historyItem: PhotoHistoryItem,
        newVersions?: Record<string, number>,
      ) => {
        const store = useSaatirilStore.getState()
        if (store.currentProject) {
          const existingIdx = store.currentProject.photoHistory.findIndex(
            (h) => h.student.id === student.id && h.channel === myChannel
          )
          let newHistory: PhotoHistoryItem[]
          if (existingIdx !== -1) {
            newHistory = [...store.currentProject.photoHistory]
            newHistory[existingIdx] = historyItem
          } else {
            newHistory = [...store.currentProject.photoHistory, historyItem]
          }
          const updatedProject = {
            ...store.currentProject,
            photoHistory: newHistory,
            captureVersions: newVersions ?? store.currentProject.captureVersions,
          }
          store.updateCurrentProject(updatedProject)
          // SYNC_DB is now lightweight — photos stripped, only metadata sent
          // (captureVersions IS included so admin/MC see the same version numbers)
          emitLocal('SYNC_DB', { project: stripFrameForSync(updatedProject) })
        }
        setSending(false)
        isCapturingRef.current = false
        resetOpState()
      }

      // ── Compute versioned filename helper ──────────────────────────────────
      // Reads the per-student+channel capture counter from the project, increments
      // it, and returns { version, newVersions, filename } so the caller can
      // (a) use the filename for the disk save, and (b) pass newVersions to
      // finishCapture so the counter persists.
      const proj0 = useSaatirilStore.getState().currentProject
      const computeVersionedFilename = (
        student: Student,
        isPhotoshootModeFlag: boolean,
      ): { version: number; newVersions: Record<string, number>; filename: string } => {
        const versionKey = `${student.id}_${myChannel}`
        const currentVersions = proj0?.captureVersions ?? {}
        const prevVersion = currentVersions[versionKey] ?? 0
        const version = prevVersion + 1
        const newVersions = { ...currentVersions, [versionKey]: version }
        const filename = isPhotoshootModeFlag
          ? buildPhotoshootFilename(student.nim, student.nama, myChannel, version, student.id)
          : buildFilename(student.nim, student.nama, 1, 'Toga', version, student.id) // placeholder; standard mode overrides below
        return { version, newVersions, filename }
      }

      // Photoshoot mode: save after 1 photo
      if (isPhotoshoot && photoCount >= 1) {
        if (!currentTarget) {
          console.warn('[SAATIRIL OP] finalizeCapture: opCurrentTarget is null — aborting save')
          // CRITICAL: tell the operator WHY the photo wasn't saved, so they
          // don't think it was captured successfully. This happens when MC
          // resets a student but hasn't re-sent them yet.
          toast({
            title: 'Foto Tidak Tersimpan',
            description: 'Tidak ada peserta aktif. Minta MC mengirim ulang peserta, lalu foto kembali.',
            variant: 'destructive',
          })
          setSending(false)
          isCapturingRef.current = false
          resetOpState()
          return
        }
        setSending(true)
        const student = currentTarget
        const allPhotos = [...currentPhotos]
        const historyItem: PhotoHistoryItem = {
          student: { ...student },
          photos: allPhotos,
          channel: myChannel,
        }
        saveProjectsToStorageNow()
        setMcCallBuffer((prev) => prev.filter((s) => s.id !== student.id))

        // ── VERSIONED FILENAME ────────────────────────────────────────────────
        // Each capture (incl. retakes after MC reset) gets a unique version so
        // retakes create NEW files on disk instead of overwriting.
        // v1 → `NIM_Nama.jpg`, v2 → `NIM_Nama_v2.jpg`, …
        const { version, newVersions, filename: vFilename } = computeVersionedFilename(student, true)
        console.log(`[SAATIRIL OP] Photoshoot capture v${version} for ${student.nama}: ${vFilename}`)

        console.log('[SAATIRIL OP] Emitting PHOTOS_SAVED for student:', student.nama, 'channel:', myChannel, 'version:', version)

        // PHOTOS_SAVED for Admin/gallery (contains photos for display + version)
        emitLocal('PHOTOS_SAVED', {
          student: { ...student, status: student.status },
          photos: allPhotos,
          channel: myChannel,
          version,
          filename: vFilename,
        })
        emitLocal('OP_PROGRESS', { channel: myChannel, status: 'Selesai — Menunggu target...' })

        // ── SAVE TO DISK ──────────────────────────────────────────────────────
        // Electron only: photos write to config.targetFolder (the folder chosen
        // at PROJECT CREATION) via IPC. In browser mode (Chrome) photos stay in
        // memory/gallery only — run via Electron desktop for permanent disk
        // saves. The operator's job is ONLY to take photos; the folder is NOT
        // picked here.
        const projConfig = useSaatirilStore.getState().currentProject?.config
        if (projConfig) {
          const api = window.saatirilAPI
          if (api?.savePhoto) {
            const targetFolder = projConfig.targetFolder
            console.log(`[SAATIRIL OP] Saving photo to disk: ${targetFolder}/${vFilename}`)
            api.savePhoto({
              base64Data: allPhotos[0],
              filename: vFilename,
              targetFolder,
              // Pass backupFolder + projectName so the Electron savePhoto IPC
              // creates a project subfolder in the backup folder (mirrors
              // local structure: backupFolder/projectName/filename).
              backupFolder: projConfig.driveFolder ?? null,
              projectName: useSaatirilStore.getState().currentProject?.name ?? null,
            }).then((path: string | null) => {
              // Detect the legacy fake-delegation sentinel returned by an OLD
              // operator-exe preload (pre-fix). The new preload (after CHANGE 3)
              // returns a real filesystem path or null — never this sentinel.
              if (path === 'saved-via-admin-socket') {
                console.log(`[SAATIRIL OP] Photo delegated — Admin will save to disk via PHOTOS_SAVED event. (${vFilename})`)
                return
              }
              if (path) {
                console.log(`[SAATIRIL OP] ✓ Photo saved to disk (local redundancy): → ${path}`)
              } else {
                console.warn(`[SAATIRIL OP] ✗ Photo FAILED to save to disk: ${targetFolder}/${vFilename}`)
                toast({
                  title: 'Gagal Simpan ke Disk',
                  description: `Foto ${vFilename} tidak tersimpan. Cek ruang disk & folder target. Admin tetap akan mencoba simpan via PHOTOS_SAVED.`,
                  variant: 'destructive',
                })
              }
            }).catch((err: Error) => {
              console.error('[SAATIRIL OP] Error saving photo to disk:', err)
              toast({
                title: 'Error Simpan Foto',
                description: err.message || 'Terjadi kesalahan saat menyimpan ke disk.',
                variant: 'destructive',
              })
            })
          } else {
            // Browser mode (operator opened in Chrome for camera flags, etc.).
            // The operator does NOT save to its own disk here — the Admin panel
            // (running in Electron) receives the PHOTOS_SAVED socket event and
            // saves to config.targetFolder via its own IPC. So the photo IS
            // saved to disk; we just skip the operator's local save silently.
            console.log('[SAATIRIL OP] Browser mode — operator disk save skipped. Admin (Electron) will save via PHOTOS_SAVED event.')
          }
        }

        // IMMEDIATE: update local state + emit lightweight SYNC_DB (no delays!)
        finishCapture(student, historyItem, newVersions)
        return
      }

      // Standard mode (single/dual): 2 photos
      if (photoCount === 1) {
        isCapturingRef.current = false
        emitLocal('OP_PROGRESS', { channel: myChannel, status: 'Pose 1 OK — Siap Foto 2' })
      } else if (photoCount >= 2) {
        if (!currentTarget) {
          console.warn('[SAATIRIL OP] finalizeCapture: opCurrentTarget is null — aborting save')
          toast({
            title: 'Foto Tidak Tersimpan',
            description: 'Tidak ada peserta aktif. Minta MC mengirim ulang peserta, lalu foto kembali.',
            variant: 'destructive',
          })
          setSending(false)
          isCapturingRef.current = false
          resetOpState()
          return
        }
        setSending(true)
        const student = currentTarget
        const allPhotos = [...currentPhotos]
        const historyItem: PhotoHistoryItem = {
          student: { ...student },
          photos: allPhotos,
          channel: myChannel,
        }
        updateStudentStatus(student.id, 'done')
        saveProjectsToStorageNow()

        // ── VERSIONED FILENAMES ───────────────────────────────────────────────
        // Standard mode: 2 photos (Toga + Ijazah), both share the same version.
        // v1 → `NIM_Nama_1_Toga.jpg` + `NIM_Nama_2_Ijazah.jpg`
        // v2 → `NIM_Nama_1_Toga_v2.jpg` + `NIM_Nama_2_Ijazah_v2.jpg`
        const { version, newVersions } = computeVersionedFilename(student, false)
        const togaFilename = buildFilename(student.nim, student.nama, 1, 'Toga', version, student.id)
        const ijazahFilename = buildFilename(student.nim, student.nama, 2, 'Ijazah', version, student.id)
        console.log(`[SAATIRIL OP] Standard capture v${version} for ${student.nama}: ${togaFilename}, ${ijazahFilename}`)

        console.log('[SAATIRIL OP] Emitting STUDENT_DONE + PHOTOS_SAVED for student:', student.nama, 'channel:', myChannel, 'version:', version)

        // PRIORITY 1: STUDENT_DONE — lightweight event for IMMEDIATE MC unblocking
        // This fires BEFORE the heavy PHOTOS_SAVED so MC can call next student instantly
        emitLocal('STUDENT_DONE', {
          studentId: student.id,
          channel: myChannel,
        })

        // PRIORITY 2: PHOTOS_SAVED — contains photos for Admin gallery + version
        emitLocal('PHOTOS_SAVED', {
          student: { ...student, status: 'done' },
          photos: allPhotos,
          channel: myChannel,
          version,
          filename: togaFilename,
        })
        emitLocal('OP_PROGRESS', { channel: myChannel, status: 'Selesai — Menunggu target...' })

        // ── SAVE TO DISK ──────────────────────────────────────────────────────
        // Electron only: photos write to config.targetFolder (folder chosen at
        // PROJECT CREATION) via IPC. In browser mode photos stay in
        // memory/gallery — run via Electron desktop for permanent disk saves.
        const projConfig = useSaatirilStore.getState().currentProject?.config
        if (projConfig) {
          const api = window.saatirilAPI
          if (api?.savePhoto) {
            const targetFolder = projConfig.targetFolder
            console.log(`[SAATIRIL OP] Saving 2 photos to disk: ${targetFolder}/`)
            Promise.all([
              api.savePhoto({
                base64Data: allPhotos[0],
                filename: togaFilename,
                targetFolder,
                backupFolder: projConfig.driveFolder ?? null,
                projectName: useSaatirilStore.getState().currentProject?.name ?? null,
              }),
              api.savePhoto({
                base64Data: allPhotos[1],
                filename: ijazahFilename,
                targetFolder,
                backupFolder: projConfig.driveFolder ?? null,
                projectName: useSaatirilStore.getState().currentProject?.name ?? null,
              }),
            ]).then(([path1, path2]) => {
              // Detect the legacy fake-delegation sentinel returned by an OLD
              // operator-exe preload (pre-fix). The new preload (after CHANGE 3)
              // returns real filesystem paths or null — never this sentinel.
              const SENTINEL = 'saved-via-admin-socket'
              const delegated1 = path1 === SENTINEL
              const delegated2 = path2 === SENTINEL
              if (delegated1 && delegated2) {
                console.log(`[SAATIRIL OP] Photos delegated — Admin will save to disk via PHOTOS_SAVED event. (${togaFilename}, ${ijazahFilename})`)
                return
              }
              const ok1 = !!path1 && !delegated1
              const ok2 = !!path2 && !delegated2
              if (ok1 && ok2) {
                console.log(`[SAATIRIL OP] ✓ Photos saved to disk (local redundancy):\n  → ${path1}\n  → ${path2}`)
              } else if (ok1 || ok2) {
                console.warn(`[SAATIRIL OP] ✗ Partial save: toga=${ok1} ijazah=${ok2}`)
                toast({
                  title: 'Gagal Simpan ke Disk',
                  description: 'Sebagian foto tidak tersimpan. Cek ruang disk & folder target. Admin tetap akan mencoba simpan via PHOTOS_SAVED.',
                  variant: 'destructive',
                })
              } else {
                console.warn(`[SAATIRIL OP] ✗ Photos FAILED to save: toga=${ok1} ijazah=${ok2}`)
                toast({
                  title: 'Gagal Simpan ke Disk',
                  description: 'Foto tidak tersimpan. Cek ruang disk & folder target. Admin tetap akan mencoba simpan via PHOTOS_SAVED.',
                  variant: 'destructive',
                })
              }
            }).catch((err) => {
              console.error('[SAATIRIL OP] Error saving photos to disk:', err)
              toast({
                title: 'Error Simpan Foto',
                description: err.message || 'Terjadi kesalahan saat menyimpan ke disk.',
                variant: 'destructive',
              })
            })
          } else {
            // Browser mode (operator opened in Chrome for camera flags, etc.).
            // The operator does NOT save to its own disk here — the Admin panel
            // (running in Electron) receives the PHOTOS_SAVED socket event and
            // saves to config.targetFolder via its own IPC. So the photo IS
            // saved to disk; we just skip the operator's local save silently.
            console.log('[SAATIRIL OP] Browser mode — operator disk save skipped. Admin (Electron) will save via PHOTOS_SAVED event.')
          }
        }

        // IMMEDIATE: update local state + emit lightweight SYNC_DB (no delays!)
        finishCapture(student, historyItem, newVersions)
      }
    },
    [myChannel, addOpCapturedPhoto, updateStudentStatus, saveProjectsToStorageNow, resetOpState, toast],
  )

  // ── Photo capture logic ──────────────────────────────────────────────────
  const handleCapture = useCallback(() => {
    if (!opCurrentTarget) return
    if (photoshoot) {
      if (capturePhase !== 'ready-1') return
    } else {
      if (capturePhase !== 'ready-1' && capturePhase !== 'ready-2') return
    }
    if (isCapturingRef.current) return
    isCapturingRef.current = true

    const canvas = canvasRef.current
    const video = videoRef.current
    if (!canvas) return

    const targetWidth = CAPTURE_TARGET_WIDTH
    const targetHeight = Math.round(targetWidth / aspectRatio)
    canvas.width = targetWidth
    canvas.height = targetHeight

    const ctx = canvas.getContext('2d')
    if (!ctx) return
    enableHighQualityCapture(ctx)

    ctx.fillStyle = '#000000'
    ctx.fillRect(0, 0, targetWidth, targetHeight)

    if (video && video.readyState >= 2) {
      const videoWidth = video.videoWidth
      const videoHeight = video.videoHeight
      const videoRatio = videoWidth / videoHeight
      let sx = 0, sy = 0, sw = videoWidth, sh = videoHeight
      if (videoRatio > aspectRatio) {
        sw = videoHeight * aspectRatio
        sx = (videoWidth - sw) / 2
      } else {
        sh = videoWidth / aspectRatio
        sy = (videoHeight - sh) / 2
      }
      if (cssFilter !== 'none') ctx.filter = cssFilter
      ctx.drawImage(video, sx, sy, sw, sh, 0, 0, targetWidth, targetHeight)
      ctx.filter = 'none'
      // Sharpen the captured frame for a crisp, professional result — applied
      // BEFORE the frame overlay so text/logos aren't double-edge-enhanced.
      applyCaptureSharpening(ctx, canvas)
    } else {
      ctx.fillStyle = '#1a0b2e'
      ctx.fillRect(0, 0, targetWidth, targetHeight)
      ctx.fillStyle = '#533485'
      ctx.font = 'bold 48px sans-serif'
      ctx.textAlign = 'center'
      ctx.textBaseline = 'middle'
      ctx.fillText('NO CAMERA SIGNAL', targetWidth / 2, targetHeight / 2)
    }

    if (frameImgRef.current) {
      ctx.drawImage(frameImgRef.current, 0, 0, targetWidth, targetHeight)
      finalizeCapture(canvas)
    } else if (frameData) {
      const frameImg = new Image()
      frameImg.crossOrigin = 'anonymous'
      frameImg.onload = () => { ctx.drawImage(frameImg, 0, 0, targetWidth, targetHeight); finalizeCapture(canvas) }
      frameImg.onerror = () => { finalizeCapture(canvas) }
      frameImg.src = frameData
    } else {
      finalizeCapture(canvas)
    }
  }, [opCurrentTarget, capturePhase, aspectRatio, cssFilter, frameData, finalizeCapture, photoshoot])

  // ── Shutter: Timer logic ─────────────────────────────────────────────────
  const handleCaptureRef = useRef(handleCapture)
  useEffect(() => { handleCaptureRef.current = handleCapture }, [handleCapture])
  const handleCaptureClickRef = useRef<() => void>(() => {})

  // ── Hot Folder capture: finalize WITHOUT drawing from video ──
  // Unlike handleCapture (which draws the <video> frame to canvas),
  // this function assumes the canvas ALREADY has the Canon photo drawn
  // (by the hot folder watcher). It only adds the frame overlay + calls
  // finalizeCapture. This preserves the Canon photo instead of overwriting
  // it with the webcam frame.
  const handleHotFolderCapture = useCallback(() => {
    if (!opCurrentTarget) return
    if (photoshoot) {
      if (capturePhase !== 'ready-1') return
    } else {
      if (capturePhase !== 'ready-1' && capturePhase !== 'ready-2') return
    }
    if (isCapturingRef.current) return
    isCapturingRef.current = true

    const canvas = canvasRef.current
    if (!canvas) { isCapturingRef.current = false; return }
    const ctx = canvas.getContext('2d')
    if (!ctx) { isCapturingRef.current = false; return }

    // Canvas already has the Canon photo drawn by the hot folder watcher.
    // Just add the frame overlay (same logic as handleCapture).
    const targetWidth = canvas.width
    const targetHeight = canvas.height
    if (frameImgRef.current) {
      ctx.drawImage(frameImgRef.current, 0, 0, targetWidth, targetHeight)
      finalizeCapture(canvas)
    } else if (frameData) {
      const frameImg = new Image()
      frameImg.crossOrigin = 'anonymous'
      frameImg.onload = () => { ctx.drawImage(frameImg, 0, 0, targetWidth, targetHeight); finalizeCapture(canvas) }
      frameImg.onerror = () => { finalizeCapture(canvas) }
      frameImg.src = frameData
    } else {
      finalizeCapture(canvas)
    }
  }, [opCurrentTarget, capturePhase, frameData, finalizeCapture, photoshoot])

  const handleHotFolderCaptureRef = useRef(handleHotFolderCapture)
  useEffect(() => { handleHotFolderCaptureRef.current = handleHotFolderCapture }, [handleHotFolderCapture])

  // ── EOS live view: FFmpeg captures the camera software's live view window ──
  // The main process grabs the live view window of Imaging Edge ("Remote") or
  // EOS Utility ("Remote Live View") with FFmpeg (gdigrab) and streams it to
  // the <img> in renderCameraView, while the webcam <video> stays hidden and
  // released. The button is a toggle: a second click stops the capture, and
  // the camera effect (dependency eosLiveViewActive) restarts the webcam.
  const eosLiveViewOff = useCallback((status: string) => {
    eosLiveViewActiveRef.current = false
    setEosLiveViewActive(false)
    setEosLiveViewMjpegUrl(null)
    setHotFolderStatus(status)
  }, [])

  // Token for the start flow: a stop (or a newer click) while FFmpeg is
  // still starting must not apply the stale result afterwards.
  const eosLiveViewFlowRef = useRef(0)

  // eosLiveViewOn(): applies a running capture, however it was started
  // (found automatically or picked in the window picker).
  const eosLiveViewOn = useCallback((title: string, url: string) => {
    eosLiveViewActiveRef.current = true
    setEosLiveViewMjpegUrl(url)
    setEosLiveViewActive(true)
    setCameraAvailable(true)
    setHotFolderStatus('EOS Live: ' + (title.length > 26 ? title.slice(0, 26) + '…' : title))
  }, [])

  // ── EOS live view: show only the live display area of the captured window ──
  // Two live frames a second apart are compared; the area that changed is the
  // camera's display area, and only that is displayed, centred like the saved
  // photo. The measured area is re-checked every second — the window layout
  // may change any time.
  // The camera software's own UI is busy right around a shot too (a new
  // thumbnail drops into the film strip, reviewing the strip scrolls it), and
  // a naive measurement then spans that UI as well — the black margins come
  // back, just after a photo. So a measurement far from what is on screen is
  // applied only once it holds for EOS_CROP_CONFIRM_PAIRS pairs, while the
  // last good area stays on screen; a return to a recently shown area (the
  // strip went quiet again) applies at once. While the stream gives nothing
  // measurable — a frozen live view keeps its layout — the last good area is
  // kept as well, and so is one across a stream restart of the same size
  // (the capture re-binds to the same window).
  const eosCropRef = useRef<EosCrop>(null)           // mirrors the applied crop
  const eosPendingRef = useRef<{ area: EosArea; count: number } | null>(null)
  const eosAreaMemoryRef = useRef<EosArea[]>([])      // the last two distinct areas
  const eosPrevSampleRef = useRef<EosFrameSample | null>(null)
  // Black-frame monitoring: counts consecutive pure-black samples. After
  // EOS_BLACK_FRAME_RESTART, eosRestartRef.current() auto-restarts the capture.
  const eosBlackFrameCountRef = useRef(0)
  const eosRestartRef = useRef<(() => void) | null>(null)

  const applyEosCrop = useCallback((next: EosArea | null) => {
    const stored = eosCropRef.current
    if (!next) {
      eosPendingRef.current = null // nothing measurable → keep the last good area
      return
    }
    if (!stored) {
      // the first measurement of this stream
    } else {
      const close = (a: EosArea, b: EosArea) =>
        a.nw === b.nw && a.nh === b.nh
        && Math.abs(a.sx - b.sx) <= a.nw * 0.02 && Math.abs(a.sy - b.sy) <= a.nh * 0.02
        && Math.abs(a.sw - b.sw) <= a.nw * 0.02 && Math.abs(a.sh - b.sh) <= a.nh * 0.02
      if (close(stored, next)) {
        eosPendingRef.current = null // the same area — keep the position stable
        return
      }
      const big = (a: EosArea, b: EosArea) =>
        Math.abs(a.sx - b.sx) > a.nw * 0.25 || Math.abs(a.sy - b.sy) > a.nh * 0.25
        || Math.abs(a.sw - b.sw) > a.nw * 0.25 || Math.abs(a.sh - b.sh) > a.nh * 0.25
      if (eosAreaMemoryRef.current.some((a) => close(a, next))) {
        // back to a recently shown area (the camera software's UI went
        // quiet again) — apply at once
      } else if (big(stored, next)) {
        // a far measurement: apply only once it holds, pair after pair
        const pending = eosPendingRef.current
        const count = pending && close(pending.area, next) ? pending.count + 1 : 1
        eosPendingRef.current = { area: next, count }
        if (count < EOS_CROP_CONFIRM_PAIRS) return
      }
      // a small move applies at once — push what was on screen to the memory
      const memory = eosAreaMemoryRef.current.filter((a) => !close(a, stored))
      memory.unshift(stored)
      eosAreaMemoryRef.current = memory.slice(0, 2)
    }
    eosPendingRef.current = null
    eosCropRef.current = next
    setEosCrop(next)
  }, [])

  const runEosCropDetection = useCallback(() => {
    const img = eosLiveImgRef.current
    if (!img || !img.complete || !img.naturalWidth) return
    const cur = sampleEosFrame(img)
    const prev = eosPrevSampleRef.current
    eosPrevSampleRef.current = cur
    if (!cur) return

    // ── Stream health: detect pure-black frames (ffmpeg stalling / window hidden) ──
    // A dark SCENE still has some brighter pixels (max luminance > 2). A
    // pure-black frame (max ≤ 2) means gdigrab is producing nothing — the
    // Imaging Edge window is occluded, minimized, or ffmpeg stalled. Count
    // consecutive black frames; after EOS_BLACK_FRAME_RESTART (5s at 1Hz),
    // auto-restart the capture so the operator doesn't have to click anything.
    let maxLum = 0
    const lumLen = cur.lum.length
    for (let i = 0; i < lumLen; i++) {
      if (cur.lum[i] > maxLum) {
        maxLum = cur.lum[i]
        if (maxLum > 2) break // early exit — frame has real content
      }
    }
    if (maxLum <= 2) {
      eosBlackFrameCountRef.current++
      console.warn(`[EOS Live View] Pure-black frame (#${eosBlackFrameCountRef.current}/${EOS_BLACK_FRAME_RESTART}) — stream may be stalled`)
      if (eosBlackFrameCountRef.current >= EOS_BLACK_FRAME_RESTART) {
        eosBlackFrameCountRef.current = 0
        eosRestartRef.current?.()
      }
      return // don't run crop detection on a black frame
    }
    eosBlackFrameCountRef.current = 0

    if (!prev || prev.nw !== cur.nw || prev.nh !== cur.nh) {
      // first sample, or the stream changed size (the window was resized):
      // nothing to compare yet — and a stored area of the old size is void
      const stored = eosCropRef.current
      if (stored && (stored.nw !== cur.nw || stored.nh !== cur.nh)) {
        eosCropRef.current = null
        eosPendingRef.current = null
        eosAreaMemoryRef.current = []
        setEosCrop(null)
      }
      // Don't try variance on the first sample — for centered content (the
      // common pillarboxed case), object-cover already shows the centre
      // correctly with eosCrop=null. Detection runs on the SECOND sample
      // (needs prev for motion) and only applies a crop if the image is
      // off-centre. This avoids flickering an initial wrong crop.
      return
    }

    // ── LOCK: once a crop is established, keep it. Re-detecting every 1s
    // causes the crop to flicker — each sample produces a slightly different
    // bounding box on an active live camera feed (motion at the boundary
    // changes which columns cross the variance threshold), and the CSS
    // repositions the <img> accordingly → visible jump between "full" and
    // "not full". The crop only clears on stream size change (handled above)
    // or stream restart. Black-frame monitoring still runs above. ──
    if (eosCropRef.current) return

    // ── Detect — but only apply the crop if the image is OFF-CENTRE. ──
    // For centred content (pillarboxed: black bars left + right, image in
    // the centre — the Sony/Canon rotated-portrait case), object-cover on
    // the <img> ALREADY shows the centre correctly: it fills the portrait
    // box by scaling the landscape frame to match the box height, and the
    // width overflows → the black bars on the sides are cropped away, the
    // centred image strip fills the box. Applying a crop there is
    // counterproductive: it re-detects every second and the tiny boundary
    // differences flicker. Only crop when the image is genuinely off-centre
    // (a settings panel on one side shifts the live area).
    const motionArea = detectEosDisplayArea(prev, cur)
    if (motionArea && !isCropCentered(motionArea)) {
      applyEosCrop(motionArea)
      return
    }
    const varianceArea = detectEosDisplayAreaByVariance(cur)
    if (varianceArea && !isCropCentered(varianceArea)) {
      applyEosCrop(varianceArea)
      return
    }
    // Both returned null OR both are centred → eosCrop stays null →
    // object-cover handles the display (always correct for centred content,
    // stable — no flickering).
  }, [applyEosCrop])

  useEffect(() => {
    if (!eosLiveViewMjpegUrl) {
      eosPrevSampleRef.current = null
      return // the measured area survives a capture restart of the same size
    }
    const first = window.setTimeout(runEosCropDetection, 300) // first frame decoded by then
    const repeat = window.setInterval(runEosCropDetection, 1000)
    return () => {
      window.clearTimeout(first)
      window.clearInterval(repeat)
      eosPrevSampleRef.current = null
    }
  }, [eosLiveViewMjpegUrl, runEosCropDetection])

  // captureEosLiveView({ pick: true }): the operator says the window being
  // shown is the wrong one → open the picker without stopping the capture.
  const captureEosLiveView = useCallback(async (options?: { pick?: boolean }) => {
    const api = (window as any).saatirilAPI
    const flow = ++eosLiveViewFlowRef.current

    if (options?.pick) {
      if (!api?.ffmpegCaptureStart || !api?.ffmpegCaptureWindows) {
        alert('Memilih window hanya tersedia di Saatiril Desktop (portable.exe).')
        return
      }
      setEosPickerError('')
      setEosPicker({ open: true, hint: 'Pilih window yang menampilkan gambar live view kamera.' })
      return
    }

    // Second click → stop the EOS live view and return to the webcam.
    if (eosLiveViewActiveRef.current) {
      await api?.ffmpegCaptureStop?.().catch(() => {})
      eosLiveViewOff('EOS Live View dihentikan — webcam aktif.')
      return
    }
    if (!api?.ffmpegCaptureStart) {
      alert('Live View EOS hanya tersedia di Saatiril Desktop (portable.exe).')
      return
    }
    eosLiveViewActiveRef.current = true // keeps the webcam off while FFmpeg starts
    setHotFolderStatus('Mencari window live view kamera...')
    try {
      // Resolves as soon as the first frame arrived — or with an error code
      // and the reason in `detail` when no live view window could be started.
      const result = await api.ffmpegCaptureStart()
      if (flow !== eosLiveViewFlowRef.current) return
      if (result?.success && result.url) {
        const title = String(result.title || '')
        eosLiveViewOn(title, result.url)
        console.log('[EOS Live View] started:', title, '→', result.url)
        toast({
          title: 'Live View EOS aktif',
          description:
            'Biarkan window live view kamera terbuka dan tidak tertutup jendela lain. ' +
            'Kalau yang tampil bukan gambar kamera, klik "Pilih window lain".',
        })
        return
      }
      console.warn('[EOS Live View] start failed:', result?.error, result?.detail)
      await api.ffmpegCaptureStop?.().catch(() => {})
      if (flow !== eosLiveViewFlowRef.current) return
      eosLiveViewOff(EOS_LIVE_VIEW_ERRORS[result?.error as string] || 'EOS Live View gagal — webcam aktif.')
      // Another window only helps when the app itself can capture: offer the
      // picker with the main process's reason as the hint (what is open, what is not).
      const pickable =
        typeof api.ffmpegCaptureWindows === 'function' &&
        result?.error !== 'unsupported-platform' && result?.error !== 'ffmpeg-not-found'
      if (pickable) {
        setEosPickerError('')
        setEosPicker({ open: true, hint: String(result?.detail || '') })
      }
    } catch (e) {
      console.error('[EOS Live View] Error:', e)
      await api.ffmpegCaptureStop?.().catch(() => {})
      if (flow !== eosLiveViewFlowRef.current) return
      eosLiveViewOff('EOS Live View gagal — webcam aktif.')
    }
  }, [eosLiveViewOff, eosLiveViewOn, toast])

  // ── Auto-restart: when the stream produces pure-black frames for too long
  // (window occluded / minimized / ffmpeg stalled), runEosCropDetection calls
  // eosRestartRef.current(). This stops the dead capture and starts a fresh
  // one after a 1.5s cool-down — the operator doesn't have to click anything.
  const restartEosCapture = useCallback(async () => {
    const api = (window as any).saatirilAPI
    console.warn('[EOS Live View] Stream black for too long — auto-restarting FFmpeg capture')
    setHotFolderStatus('Stream hitam — memulai ulang live view...')
    const flow = ++eosLiveViewFlowRef.current
    await api?.ffmpegCaptureStop?.().catch(() => {})
    eosLiveViewActiveRef.current = false
    // Clear stale crop + black-frame counter so the fresh stream re-detects
    eosCropRef.current = null
    eosPendingRef.current = null
    eosAreaMemoryRef.current = []
    eosPrevSampleRef.current = null
    eosBlackFrameCountRef.current = 0
    setEosCrop(null)
    // Wait for the main process to fully release the old capture before restart
    setTimeout(() => {
      if (flow !== eosLiveViewFlowRef.current) return // user clicked stop in the meantime
      void captureEosLiveView()
    }, 1500)
  }, [captureEosLiveView])

  // Wire restartEosCapture into the ref so runEosCropDetection can call it
  // without being a dependency (avoids re-creating the interval on every restart).
  useEffect(() => {
    eosRestartRef.current = restartEosCapture
  }, [restartEosCapture])

  // ── Window picker (no live view window found / wrong window shown) ──
  const loadEosPickerWindows = useCallback(async () => {
    const api = (window as any).saatirilAPI
    setEosPickerWindows(null)
    try {
      const list = await api?.ffmpegCaptureWindows?.()
      setEosPickerWindows(Array.isArray(list) ? list : [])
    } catch (e) {
      console.error('[EOS Live View] listing windows failed:', e)
      setEosPickerWindows([])
    }
  }, [])

  useEffect(() => {
    if (eosPicker.open) void loadEosPickerWindows()
  }, [eosPicker.open, loadEosPickerWindows])

  const closeEosPicker = useCallback(async () => {
    setEosPicker({ open: false, hint: '' })
    setEosPickerError('')
    // A capture that was showing before the picker opened may have been
    // replaced by a failed attempt — do not keep a dead stream on screen.
    if (!eosLiveViewActiveRef.current) return
    const url = await (window as any).saatirilAPI?.ffmpegCaptureUrl?.().catch(() => null)
    if (eosLiveViewActiveRef.current && !url) eosLiveViewOff('EOS Live View berhenti — webcam aktif.')
  }, [eosLiveViewOff])

  const pickEosWindow = useCallback(async (name: string) => {
    const api = (window as any).saatirilAPI
    if (!api?.ffmpegCaptureStart || eosPickerBusy) return
    const flow = ++eosLiveViewFlowRef.current
    setEosPickerBusy(name)
    setEosPickerError('')
    try {
      const result = await api.ffmpegCaptureStart(name)
      if (flow !== eosLiveViewFlowRef.current) return
      if (result?.success && result.url) {
        eosLiveViewOn(name, result.url)
        setEosPicker({ open: false, hint: '' })
        toast({
          title: 'Live View EOS aktif',
          description: `Menampilkan window "${name}". Biarkan window itu terbuka dan tidak tertutup jendela lain.`,
        })
        return
      }
      console.warn('[EOS Live View] picked window failed:', name, result?.error, result?.detail)
      await api.ffmpegCaptureStop?.().catch(() => {})
      if (flow !== eosLiveViewFlowRef.current) return
      setEosPickerError(
        `Window "${name}" tidak bisa ditangkap. ` + (EOS_LIVE_VIEW_ERRORS[result?.error as string] || 'Pilih window lain.'),
      )
      // The capture that was showing before is gone (the attempt replaced it).
      if (eosLiveViewActiveRef.current && !(await api.ffmpegCaptureUrl?.().catch(() => null))) {
        eosLiveViewOff('EOS Live View berhenti — webcam aktif.')
      }
    } catch (e) {
      console.error('[EOS Live View] pick failed:', e)
      if (flow !== eosLiveViewFlowRef.current) return
      setEosPickerError(`Window "${name}" tidak bisa ditangkap: ${(e as Error).message}`)
    } finally {
      setEosPickerBusy('')
    }
  }, [eosLiveViewOff, eosLiveViewOn, eosPickerBusy, toast])

  // Rendered in both layouts (mobile / desktop), in a portal on <body>.
  const renderEosPicker = () =>
    eosPicker.open
      ? createPortal(
          <EosWindowPicker
            hint={eosPicker.hint}
            windows={eosPickerWindows}
            busy={eosPickerBusy}
            error={eosPickerError}
            canRetry={!eosLiveViewActive}
            onPick={(name) => { void pickEosWindow(name) }}
            onRefresh={() => { void loadEosPickerWindows() }}
            onRetry={() => {
              setEosPicker({ open: false, hint: '' })
              setEosPickerError('')
              void captureEosLiveView()
            }}
            onClose={() => { void closeEosPicker() }}
          />,
          document.body,
        )
      : null

  // The capture stopped on its own (EOS window closed, FFmpeg crashed or
  // stalled) → drop the stream; the camera effect restores the webcam.
  useEffect(() => {
    const api = (window as any).saatirilAPI
    if (typeof api?.onFfmpegCaptureEnded !== 'function') return
    const unsubscribe = api.onFfmpegCaptureEnded((info: { reason?: string; detail?: string }) => {
      console.log('[EOS Live View] capture ended:', info?.reason, info?.detail)
      if (!eosLiveViewActiveRef.current) return
      eosLiveViewOff('EOS Live View berhenti — webcam aktif.')
    })
    return () => { unsubscribe?.() }
  }, [eosLiveViewOff])

  // Leaving the operator panel: nobody displays the stream anymore.
  useEffect(() => {
    const api = (window as any).saatirilAPI
    return () => {
      if (eosLiveViewActiveRef.current) {
        eosLiveViewActiveRef.current = false
        void api?.ffmpegCaptureStop?.().catch(() => {})
      }
    }
  }, [])

  // ── DSLR Hardware Shutter Detection hook ──
  // Polls the <video> element at 5fps + detects DSLR shutter via brightness
  // dip + pixel change spike. When detected → handleCaptureRef.current().
  const { isReady: dslrShutterReady } = useHardwareShutter({
    videoRef,
    enabled: dslrShutterEnabled,
    isCapturing: sending,
    hasActiveTarget: hasActiveTarget,
    onShutter: () => { handleCaptureRef.current() },
    sensitivity: dslrShutterSensitivity,
  })

  // ── Hot Folder watcher: poll folder every 500ms for new JPEG files ──
  // When EOS Utility / Imaging Edge saves a new photo → auto-import into
  // the Saatiril capture pipeline (frame, naming, save, send to admin).
  // IMPORTANT: uses mtime baseline — only files NEWER than the baseline
  // trigger import. This prevents old photos already in the folder from
  // being auto-imported when a new participant is selected.
  const hotFolderPollingRef = useRef<ReturnType<typeof setInterval> | null>(null)
  const hotFolderImportingRef = useRef(false)
  const hotFolderBaselineMtimeRef = useRef(0) // only import files with mtime > this
  const hotFolderPrevTargetRef = useRef<string | null>(null) // track participant changes

  // When hot folder starts OR folder path changes → set baseline to current
  // newest file's mtime (so existing photos don't trigger import)
  useEffect(() => {
    if (!hotFolderEnabled || !hotFolderPath) {
      hotFolderBaselineMtimeRef.current = 0
      return
    }
    // Set baseline to current time — only photos saved AFTER this moment
    // will trigger import. This prevents old photos from being imported.
    hotFolderBaselineMtimeRef.current = Date.now()
    setHotFolderLastFile('')
    setHotFolderStatus('Watching...')
  }, [hotFolderEnabled, hotFolderPath])

  // When participant changes → reset baseline (so previous participant's
  // photo doesn't trigger import for the new participant)
  useEffect(() => {
    const currentTargetId = opCurrentTarget?.id || null
    if (currentTargetId !== hotFolderPrevTargetRef.current) {
      hotFolderPrevTargetRef.current = currentTargetId
      // Reset baseline to now — only NEW photos after this participant
      // selection will trigger import
      hotFolderBaselineMtimeRef.current = Date.now()
      setHotFolderLastFile('')
    }
  }, [opCurrentTarget?.id])

  useEffect(() => {
    if (!hotFolderEnabled || !hotFolderPath) {
      if (hotFolderPollingRef.current) {
        clearInterval(hotFolderPollingRef.current)
        hotFolderPollingRef.current = null
      }
      setHotFolderStatus('')
      return
    }
    setHotFolderStatus('Watching...')
    hotFolderPollingRef.current = setInterval(async () => {
      if (hotFolderImportingRef.current) return // skip if already importing
      if (sending) return // skip during capture processing
      if (!hasActiveTarget) return // need a participant to import for
      try {
        const api = (window as any).saatirilAPI
        if (!api?.listHotFolderFiles) return
        const files = await api.listHotFolderFiles(hotFolderPath)
        if (!files || files.length === 0) return
        // Get the newest file (sorted by mtime, newest first)
        const newest = files[0]
        // CRITICAL: only import if the file is NEWER than the baseline.
        // This prevents old photos from triggering import when a new
        // participant is selected.
        if (newest.mtime <= hotFolderBaselineMtimeRef.current) return
        if (newest.filename === hotFolderLastFile) return // already processed
        // New file detected! Read it — but ONLY a complete file: the camera
        // software streams the .JPG into the folder progressively, and a
        // half-written JPEG "loads" as a broken image whose drawImage paints
        // nothing over the canvas' black prefill → the capture saves a
        // pure-black ~39 KB photo and marks the file processed forever.
        hotFolderImportingRef.current = true
        setHotFolderStatus('Importing: ' + newest.filename)
        const read = await api.readHotFolderPhoto(hotFolderPath, newest.filename)
        const base64 = read?.status === 'complete' ? read.base64 : null
        if (base64) {
          // Draw the photo to canvas + feed into capture pipeline
          const img = new Image()
          img.onload = async () => {
            // POST-0d8153a SAFETY (1000-pax event audit): the entire body is
            // wrapped in try/finally so hotFolderImportingRef is ALWAYS released
            // — even if toDataURL / emitLocal / saveProjectsToStorageNow throws
            // (OOM, quota, encoding error). Without this, a single throw
            // permanently freezes the hot-folder watcher (hotFolderImportingRef
            // stays true → every 500ms poll skips → no further photos import →
            // event stops dead at participant N). The finally also defensively
            // resets isCapturingRef in case handleHotFolderCapture set it but
            // finalizeCapture threw before finishCapture could clear it.
            try {
              // Decode guard: a broken image can fire onload with nothing
              // drawable — capturing it would save the black canvas prefill.
              // Not ready → let the next poll retry (never mark processed).
              if (!img.naturalWidth || !img.naturalHeight) {
                setHotFolderStatus(`Menunggu foto utuh: ${newest.filename}…`)
                return
              }
              const canvas = canvasRef.current
              if (!canvas) return
              // Compute the centre-crop to the target aspect ratio FIRST, then set
              // the canvas to the crop's NATIVE dimensions — this preserves FULL
              // DSLR sensor detail (no downscale). A Canon 750D 6000×4000 cropped
              // to 2:3 portrait = 2667×4000 (10.6 MP) → JPEG 0.97 ≈ 3–6 MB, true
              // professional print quality. Capped at HOTFOLDER_MAX_WIDTH only for
              // extreme >50 MP cameras.
              const imgRatio = img.naturalWidth / img.naturalHeight
              let sx = 0, sy = 0, sw = img.naturalWidth, sh = img.naturalHeight
              if (imgRatio > aspectRatio) {
                sw = img.naturalHeight * aspectRatio
                sx = (img.naturalWidth - sw) / 2
              } else {
                sh = img.naturalWidth / aspectRatio
                sy = (img.naturalHeight - sh) / 2
              }
              let targetWidth = Math.round(sw)
              let targetHeight = Math.round(sh)
              if (targetWidth > HOTFOLDER_MAX_WIDTH) {
                targetHeight = Math.round(HOTFOLDER_MAX_WIDTH / aspectRatio)
                targetWidth = HOTFOLDER_MAX_WIDTH
              }
              canvas.width = targetWidth
              canvas.height = targetHeight
              const ctx = canvas.getContext('2d')
              if (!ctx) return
              enableHighQualityCapture(ctx)
              ctx.fillStyle = '#000000'
              ctx.fillRect(0, 0, targetWidth, targetHeight)
              // Apply CSS filter (studio, cinematic, pro, etc.) — same as webcam
              if (cssFilter !== 'none') ctx.filter = cssFilter
              ctx.drawImage(img, sx, sy, sw, sh, 0, 0, targetWidth, targetHeight)
              ctx.filter = 'none'
              // Sharpen the DSLR frame at full native resolution for crisp,
              // professional output (the unsharp pass scales with resolution,
              // so 10.6 MP gets the same crisp edge boost as 2 MP).
              applyCaptureSharpening(ctx, canvas)
              // Feed into the hot folder capture pipeline — adds frame overlay
              // + calls finalizeCapture (saves with participant name).
              handleHotFolderCaptureRef.current()
              setHotFolderLastFile(newest.filename)
              // Update baseline so this file doesn't trigger again
              hotFolderBaselineMtimeRef.current = newest.mtime
              setHotFolderStatus('Imported ✓ — waiting for next...')
            } catch (err) {
              console.error('[Hot Folder] Capture pipeline threw — resetting refs to unblock the next capture:', err)
              // Defensive: finalizeCapture → finishCapture is the normal clear
              // path; if it threw, release isCapturingRef here so the operator
              // can still capture the next student instead of being wedged.
              isCapturingRef.current = false
            } finally {
              // ALWAYS release the importing lock after the cooldown, even on
              // throw — the watcher's poll guard depends on this.
              setTimeout(() => { hotFolderImportingRef.current = false }, 1500)
            }
          }
          img.onerror = () => {
            console.warn('[Hot Folder] Failed to load image:', newest.filename)
            // Usually a still-half-written file — retry on the next poll
            // (do NOT mark processed or bump the baseline).
            setHotFolderStatus(`Menunggu foto utuh: ${newest.filename}…`)
            hotFolderImportingRef.current = false
          }
          img.src = `data:image/jpeg;base64,${base64}`
        } else if (read?.status === 'incomplete') {
          // Still being written by the camera software — retry next poll.
          // IMPORTANT: do NOT mark it processed or update the baseline.
          setHotFolderStatus(`Menunggu foto utuh: ${newest.filename}…`)
          hotFolderImportingRef.current = false
        } else {
          setHotFolderStatus('Gagal membaca: ' + newest.filename)
          hotFolderImportingRef.current = false
        }
      } catch (e) {
        // transient — keep polling
      }
    }, 500) // poll every 500ms
    return () => {
      if (hotFolderPollingRef.current) {
        clearInterval(hotFolderPollingRef.current)
        hotFolderPollingRef.current = null
      }
    }
  }, [hotFolderEnabled, hotFolderPath, hotFolderLastFile, sending, hasActiveTarget, aspectRatio])

  const cancelTimer = useCallback(() => {
    if (timerIntervalRef.current) {
      clearInterval(timerIntervalRef.current)
      timerIntervalRef.current = null
    }
    timerActiveRef.current = false
    setTimerCountdown(0)
  }, [])

  // Cancel timer interval when capture phase changes away from ready (external cleanup only)
  useEffect(() => {
    if (capturePhase !== 'ready-1' && capturePhase !== 'ready-2') {
      if (timerIntervalRef.current) {
        clearInterval(timerIntervalRef.current)
        timerIntervalRef.current = null
      }
      timerActiveRef.current = false
    }
  }, [capturePhase])

  // Derived: only show countdown when in ready phase
  const effectiveTimerCountdown = (capturePhase === 'ready-1' || capturePhase === 'ready-2') ? timerCountdown : 0

  // ── Live Mirror: emit MIRROR_COUNTDOWN when the timer ticks ────────────
  // Watches effectiveTimerCountdown (the displayed countdown — only updates
  // during the 'ready-1' / 'ready-2' phases). Each tick → mirror shows the
  // number with a pulse animation. When it hits 0, finalizeCapture emits
  // MIRROR_CAPTURE for the flash.
  const prevMirrorCountdownRef = useRef(0)
  useEffect(() => {
    if (!liveMirror) return
    if (effectiveTimerCountdown === prevMirrorCountdownRef.current) return
    prevMirrorCountdownRef.current = effectiveTimerCountdown
    emitLocal('MIRROR_COUNTDOWN', { seconds: effectiveTimerCountdown, channel: liveMirrorChannelRef.current })
  }, [liveMirror, effectiveTimerCountdown])

  const startTimer = useCallback(() => {
    if (!isTimerMode(effectiveShutterMode)) return
    if (capturePhase !== 'ready-1' && capturePhase !== 'ready-2') return
    if (timerActiveRef.current) {
      // Cancel if already running
      cancelTimer()
      return
    }

    const duration = getTimerDuration(effectiveShutterMode)
    let remaining = duration
    timerActiveRef.current = true
    setTimerCountdown(remaining)

    timerIntervalRef.current = setInterval(() => {
      remaining -= 1
      if (remaining <= 0) {
        // Time's up — capture!
        if (timerIntervalRef.current) {
          clearInterval(timerIntervalRef.current)
          timerIntervalRef.current = null
        }
        timerActiveRef.current = false
        setTimerCountdown(0)
        handleCaptureRef.current()
      } else {
        setTimerCountdown(remaining)
      }
    }, 1000)
  }, [effectiveShutterMode, capturePhase, cancelTimer])

  // ── Shutter: AI detection ────────────────────────────────────────────────
  const capturePhaseRef = useRef(capturePhase)
  useEffect(() => { capturePhaseRef.current = capturePhase }, [capturePhase])

  // AI: Initialize when camera is ready and AI shutter mode is active
  useEffect(() => {
    if (effectiveShutterMode === 'ai' && cameraAvailable && hasActiveTarget && !ai.scriptsLoaded && ai.status === 'unloaded') {
      ai.initialize().then((ok) => {
        if (ok) console.log('[SAATIRIL OP] AI initialized for shutter mode')
      })
    }
  }, [effectiveShutterMode, cameraAvailable, hasActiveTarget])

  // AI: Start/stop detection based on shutter mode
  useEffect(() => {
    if (effectiveShutterMode === 'ai' && ai.modelLoaded && cameraAvailable && videoRef.current && hasActiveTarget) {
      ai.startDetection(videoRef.current, (event: AIMomentEvent) => {
        console.log('[SAATIRIL OP] AI moment:', event.type, 'phase:', capturePhaseRef.current)
        const phase = capturePhaseRef.current
        if (event.type === 'toga' && phase === 'ready-1') {
          handleCaptureRef.current()
        } else if (event.type === 'ijazah' && phase === 'ready-2') {
          handleCaptureRef.current()
        }
      })
    } else if (effectiveShutterMode !== 'ai' && ai.isRunning) {
      ai.stopDetection()
    }
  }, [effectiveShutterMode, ai.modelLoaded, cameraAvailable, hasActiveTarget, capturePhase])

  // ── Palm trigger (hands-free shutter) ────────────────────────────────────
  // Palm detection is a TRIGGER, not a shutter mode. When the toggle is ON,
  // showing an open palm fires handleCaptureButtonClick() — which respects
  // the selected mode (manual → instant photo, timer → starts countdown).
  // Disabled in AI mode (AI already auto-triggers).
  const palmTriggerActive = palmTriggerEnabled && effectiveShutterMode !== 'ai'

  useEffect(() => {
    if (palmTriggerActive && cameraAvailable && hasActiveTarget && palm.status === 'unloaded') {
      palm.initialize().then((ok) => {
        if (ok) console.log('[SAATIRIL OP] Palm trigger initialized')
      })
    }
  }, [palmTriggerActive, cameraAvailable, hasActiveTarget])

  useEffect(() => {
    if (palmTriggerActive && (palm.status === 'model_ready' || palm.status === 'stopped') && cameraAvailable && videoRef.current && hasActiveTarget) {
      palm.startDetection(videoRef.current, {
        onPalmConfirmed: () => {
          console.log('[SAATIRIL OP] Hand confirmed — waiting for hand to leave')
        },
        onPalmLeft: () => {
          // PHOTOBOOTH TRIGGER: hand left frame → start timer/capture
          console.log('[SAATIRIL OP] Hand left frame → triggering shutter')
          handleCaptureClickRef.current()
        },
      })
    } else if (!palmTriggerActive && palm.isRunning) {
      palm.stopDetection()
    }
  }, [palmTriggerActive, palm.status, cameraAvailable, hasActiveTarget])

  // ── Cleanup on unmount ───────────────────────────────────────────────────
  useEffect(() => {
    return () => {
      cancelTimer()
      if (ai.isRunning) ai.stopDetection()
      if (palm.isRunning) palm.stopDetection()
    }
  }, [])

  // ── Shutter mode: determine if capture button should trigger timer or direct capture
  const handleCaptureButtonClick = useCallback(() => {
    if (isTimerMode(effectiveShutterMode)) {
      if (timerActiveRef.current) {
        // Cancel running timer
        cancelTimer()
      } else {
        // Start timer
        startTimer()
      }
    } else {
      // Manual mode — direct capture
      handleCapture()
    }
  }, [effectiveShutterMode, startTimer, cancelTimer, handleCapture])

  // Keep handleCaptureClickRef in sync with the latest handler
  useEffect(() => { handleCaptureClickRef.current = handleCaptureButtonClick }, [handleCaptureButtonClick])

  // ── Keyboard shortcuts (physical shutter for camera operator) ──────────────
  // Space / Enter → trigger capture (same as clicking the FOTO button)
  // Esc           → cancel a running countdown timer
  // F             → toggle app-wide fullscreen (hands-free operation)
  const cancelTimerRef = useRef(cancelTimer)
  useEffect(() => { cancelTimerRef.current = cancelTimer }, [cancelTimer])

  // Fullscreen is now managed by the parent (main-app) via props
  const isFullscreen = isAppFullscreen
  const toggleFullscreen = useCallback(() => {
    onToggleAppFullscreen?.()
  }, [onToggleAppFullscreen])
  const exitFullscreen = useCallback(() => {
    if (document.fullscreenElement) {
      document.exitFullscreen?.().catch(() => {})
    }
    onToggleAppFullscreen?.()
  }, [onToggleAppFullscreen])

  useEffect(() => {
    // Keyboard shortcut handler

    const isTypingTarget = (el: EventTarget | null): boolean => {
      if (!(el instanceof HTMLElement)) return false
      const tag = el.tagName
      return tag === 'INPUT' || tag === 'TEXTAREA' || tag === 'SELECT' || el.isContentEditable
    }

    const onKeyDown = (e: KeyboardEvent) => {
      if (isTypingTarget(e.target)) return

      if (e.key === 'Escape') {
        if (timerActiveRef.current) {
          e.preventDefault()
          cancelTimerRef.current()
        }
        return
      }

      if (e.key === ' ' || e.key === 'Enter') {
        e.preventDefault()
        handleCaptureClickRef.current()
        return
      }

      if (e.key === 'f' || e.key === 'F') {
        e.preventDefault()
        toggleFullscreen()
        return
      }
    }

    window.addEventListener('keydown', onKeyDown)
    return () => {
      window.removeEventListener('keydown', onKeyDown)
    }
  }, [toggleFullscreen])

  // ── Progress badge text ──────────────────────────────────────────────────
  const progressText = useMemo(() => {
    if (!hasActiveTarget) return 'Menunggu Arahan MC...'
    if (effectiveTimerCountdown > 0) return `Timer: ${effectiveTimerCountdown}s`
    if (effectiveShutterMode === 'ai' && ai.isRunning) {
      if (ai.momentState === 'toga_possible' || ai.momentState === 'toga_sustained') return 'AI: Toga terdeteksi...'
      if (ai.momentState === 'ijazah_possible' || ai.momentState === 'ijazah_sustained') return 'AI: Ijazah terdeteksi...'
    }
    if (palmTriggerEnabled && palm.isRunning) {
      if (palm.palmState === 'triggered') return 'Timer dimulai — bereskan pose...'
      if (palm.palmState === 'confirmed') return 'Tangan terdeteksi — lepaskan untuk mulai'
      if (palm.palmState === 'hand_detected') return 'Tangan terdeteksi...'
      if (palm.palmState === 'searching') return 'Menunggu tangan...'
    }
    if (photoshoot) {
      if (capturePhase === 'ready-1') return 'Siap Foto'
      if (capturePhase === 'sending') return 'Mengirim...'
    } else {
      if (capturePhase === 'ready-1') return 'Siap Foto 1'
      if (capturePhase === 'ready-2') return 'Pose 1 OK - Siap Foto 2'
      if (capturePhase === 'sending') return 'Mengirim...'
    }
    return 'Menunggu Arahan MC...'
  }, [hasActiveTarget, capturePhase, photoshoot, effectiveTimerCountdown, effectiveShutterMode, ai.isRunning, ai.momentState, palmTriggerEnabled, palm.isRunning, palm.palmState])

  // ── Render helpers ───────────────────────────────────────────────────────
  const getRowStyle = (student: Student): React.CSSProperties => {
    const isActive = student.status === `active_${myChannel}`
    const isSent = student.status === 'sent'
    const isNext = !photoshoot && student.id === nextPending?.id && student.status === 'pending'
    const isDone = student.status === 'done'
    if (isActive) return {
      // Active participant being photographed — MOST prominent so the operator
      // can compare this name with the one MC sent. Full gold bg + thick border
      // + strong glow + bold text.
      backgroundColor: `${THEME.gold}33`,
      borderLeft: `6px solid ${THEME.gold}`,
      boxShadow: `0 0 20px ${THEME.gold}66`,
      fontWeight: 700,
    }
    if (isSent) return { backgroundColor: `${THEME.cyan}11`, borderLeft: `4px solid ${THEME.cyan}` }
    if (isNext) return {
      // Top pending — button-like (matches MC panel) for visual consistency.
      backgroundColor: `${THEME.gold}1a`,
      borderLeft: `5px solid ${THEME.gold}`,
      boxShadow: `0 0 14px ${THEME.gold}44`,
      fontWeight: 600,
    }
    if (isDone) return { backgroundColor: '#22c55e0d', opacity: 0.55, borderLeft: `4px solid #22c55e66` }
    return { backgroundColor: THEME.panel, borderLeft: `4px solid ${THEME.border}` }
  }

  // ── Minimalist status dot (for queue list — matches MC panel style) ────
  const renderStatusDot = (status: StudentStatus) => {
    if (status === 'done') return <span className="size-2 rounded-full shrink-0" style={{ backgroundColor: '#4ade80', boxShadow: '0 0 4px #4ade8066' }} title="Selesai" />
    if (status === 'sent') return <span className="size-2 rounded-full shrink-0" style={{ backgroundColor: THEME.cyan, boxShadow: `0 0 4px ${THEME.cyan}66` }} title="Dikirim" />
    if (isActiveStatus(status)) return <span className="size-2 rounded-full shrink-0 animate-pulse" style={{ backgroundColor: THEME.gold, boxShadow: `0 0 6px ${THEME.gold}88` }} title={statusLabel(status)} />
    return <span className="size-2 rounded-full shrink-0" style={{ backgroundColor: THEME.border }} title="Menunggu" />
  }

  // ── Shutter mode selector ────────────────────────────────────────────────
  const renderShutterModeSelector = (compact = false) => {
    const availableModes = SHUTTER_MODES.filter((m) => {
      if (m.modesAllowed && !m.modesAllowed.includes(mode as CameraMode)) return false
      return true
    })

    return (
      <div className={`flex flex-col gap-1.5 min-w-0 ${compact ? '' : ''}`}>
        <p className={`font-semibold uppercase tracking-widest truncate ${compact ? 'text-[8px]' : 'text-[9px]'}`} style={{ color: THEME.muted }}>
          Mode Shutter
        </p>
        {/* Row 1: Shutter mode buttons */}
        <div className={`flex flex-wrap gap-1`}>
          {availableModes.map((m) => {
            const isActive = effectiveShutterMode === m.id
            const isLoading = (m.id === 'ai' && (ai.status === 'loading_scripts' || ai.status === 'loading_model'))

            return (
              <button
                key={m.id}
                onClick={() => {
                  if (!isLoading) {
                    setShutterMode(m.id)
                    cancelTimer()
                  }
                }}
                className={`flex items-center gap-0.5 rounded-md font-semibold transition-all duration-200 cursor-pointer min-w-0 ${
                  compact ? 'px-1 py-0.5 text-[8px]' : 'px-2 py-1.5 text-[10px]'
                } ${isActive ? 'scale-105' : 'hover:bg-white/5'}`}
                style={{
                  backgroundColor: isActive ? `${THEME.gold}33` : THEME.panel,
                  color: isActive ? THEME.gold : THEME.muted,
                  border: `1px solid ${isActive ? THEME.gold : THEME.border}`,
                  boxShadow: isActive ? `0 0 8px ${THEME.gold}22` : 'none',
                  opacity: isLoading ? 0.6 : 1,
                }}
                title={m.label}
              >
                {isLoading ? <Loader2 className="size-3 animate-spin" /> : m.icon}
                <span>{m.shortLabel}</span>
              </button>
            )
          })}
        </div>
        {/* Row 2: Palm trigger toggle (separate row for clarity — prevents overlap) */}
        {effectiveShutterMode !== 'ai' && (
          <button
            onClick={() => {
              setPalmTriggerEnabled((v) => !v)
              if (palmTriggerEnabled) palm.stopDetection()
            }}
            className={`flex items-center gap-1 rounded-md font-semibold transition-all duration-200 cursor-pointer w-full min-w-0 ${
              compact ? 'px-1 py-0.5 text-[8px]' : 'px-2 py-1.5 text-[10px]'
            } ${palmTriggerEnabled ? 'scale-[1.02]' : 'hover:bg-white/5'}`}
            style={{
              backgroundColor: palmTriggerEnabled ? '#22c55e22' : THEME.panel,
              color: palmTriggerEnabled ? '#4ade80' : THEME.muted,
              border: `1px solid ${palmTriggerEnabled ? '#22c55e' : THEME.border}`,
              boxShadow: palmTriggerEnabled ? '0 0 8px #22c55e22' : 'none',
            }}
            title="Trigger Tangan — tunjukkan tangan, lalu lepaskan untuk memulai timer/foto"
          >
            {palm.status === 'loading_scripts' || palm.status === 'loading_model' ? (
              <Loader2 className="size-3 animate-spin" />
            ) : (
              <Hand className="size-3" />
            )}
            <span className="font-bold">Trigger Tangan</span>
            {palmTriggerEnabled && (
              <>
                <span style={{ color: THEME.muted }}>•</span>
                <span className={`text-[8px] ${compact ? '' : 'text-[9px]'}`} style={{
                  color: palm.palmState === 'triggered' ? '#4ade80' : palm.palmState === 'confirmed' ? '#4ade80' : palm.palmState === 'hand_detected' ? THEME.gold : THEME.muted
                }}>
                  {palm.palmState === 'triggered'
                    ? 'Timer dimulai ✓'
                    : palm.palmState === 'confirmed'
                      ? 'Lepas tangan = mulai'
                      : palm.palmState === 'hand_detected'
                        ? 'Tangan terdeteksi...'
                        : palm.isRunning
                          ? 'Tunjukkan tangan'
                          : ''}
                </span>
              </>
            )}
          </button>
        )}

        {/* Row 2b: DSLR Hardware Shutter toggle (USB Streaming + capture card) */}
        <button
          onClick={() => setDslrShutterEnabled((v) => !v)}
          className={`flex items-center gap-1 rounded-md font-semibold transition-all duration-200 cursor-pointer w-full min-w-0 ${
            compact ? 'px-1 py-0.5 text-[8px]' : 'px-2 py-1.5 text-[10px]'
          } ${dslrShutterEnabled ? 'scale-[1.02]' : 'hover:bg-white/5'}`}
          style={{
            backgroundColor: dslrShutterEnabled ? `${THEME.gold}22` : THEME.panel,
            color: dslrShutterEnabled ? THEME.gold : THEME.muted,
            border: `1px solid ${dslrShutterEnabled ? THEME.gold : THEME.border}`,
            boxShadow: dslrShutterEnabled ? `0 0 8px ${THEME.gold}22` : 'none',
          }}
          title={`DSLR Shutter — deteksi shutter fisik via USB Streaming atau HDMI capture card. Saat tombol shutter kamera ditekan, layar gelap sejenak → app otomatis capture. Untuk Sony/Canon/Nikon: set kamera ke mode "USB Streaming" (bukan PC Remote), colok kabel USB, pilih kamera dari dropdown, aktifkan toggle ini. Jika tidak terdeteksi, coba ganti sensitivity ke High.`}
        >
          <Aperture className="size-3" />
          <span className="font-bold">DSLR Shutter</span>
          <span className={`text-[7px] ${compact ? '' : 'text-[8px]'}`} style={{ color: dslrShutterEnabled ? THEME.gold : THEME.muted, opacity: 0.7 }}>(USB/HDMI)</span>
          {dslrShutterEnabled && (
            <>
              <span style={{ color: THEME.muted }}>•</span>
              <span className={`text-[8px] ${compact ? '' : 'text-[9px]'}`} style={{ color: THEME.gold }}>
                {dslrShutterReady ? 'Siap ✓' : '...'}
              </span>
            </>
          )}
        </button>
        {/* Sensitivity selector for DSLR Shutter */}
        {dslrShutterEnabled && !compact && (
          <div className="flex gap-0.5 mt-0.5">
            {(['high', 'auto', 'medium', 'low'] as const).map(s => (
              <button
                key={s}
                onClick={() => setDslrShutterSensitivity(s)}
                className={`rounded text-[8px] px-1.5 py-0.5 font-bold transition-all cursor-pointer flex-1 ${
                  dslrShutterSensitivity === s ? 'scale-[1.02]' : 'hover:bg-white/5'
                }`}
                style={{
                  backgroundColor: dslrShutterSensitivity === s ? `${THEME.gold}22` : THEME.bg,
                  color: dslrShutterSensitivity === s ? THEME.gold : THEME.muted,
                  border: `1px solid ${dslrShutterSensitivity === s ? THEME.gold : THEME.border}`,
                }}
                title={s === 'high' ? '30% brightness drop — paling sensitif, mungkin false trigger' :
                       s === 'auto' ? 'Smart detection — brightness dip + pixel change (recommended)' :
                       s === 'medium' ? '40% drop + recovery — balanced' :
                       '60% drop — only long blackouts, paling aman'}
              >
                {s === 'high' ? 'High' : s === 'auto' ? 'Auto' : s === 'medium' ? 'Med' : 'Low'}
              </button>
            ))}
          </div>
        )}

        {/* Hot Folder mode — auto-import photos from EOS Utility / Imaging Edge */}
        <button
          onClick={() => setHotFolderEnabled((v) => !v)}
          className={`flex items-center gap-1 rounded-md font-semibold transition-all duration-200 cursor-pointer w-full min-w-0 ${
            compact ? 'px-1 py-0.5 text-[8px]' : 'px-2 py-1.5 text-[10px]'
          } ${hotFolderEnabled ? 'scale-[1.02]' : 'hover:bg-white/5'}`}
          style={{
            backgroundColor: hotFolderEnabled ? `${THEME.emerald}22` : THEME.panel,
            color: hotFolderEnabled ? THEME.emerald : THEME.muted,
            border: `1px solid ${hotFolderEnabled ? THEME.emerald : THEME.border}`,
            boxShadow: hotFolderEnabled ? `0 0 8px ${THEME.emerald}22` : 'none',
          }}
          title="Hot Folder — auto-import foto dari EOS Utility / Imaging Edge. Set kamera ke PC Remote mode, colok USB, buka EOS Utility, set folder output di sini. Saat shutter ditekan → foto masuk folder → Saatiril auto-proses (frame, nama peserta, save, kirim ke admin)."
        >
          <FolderOpen className="size-3" />
          <span className="font-bold">Hot Folder</span>
          {hotFolderEnabled && (
            <>
              <span style={{ color: THEME.muted }}>•</span>
              <span className={`text-[8px] ${compact ? '' : 'text-[9px]'}`} style={{ color: THEME.emerald }}>
                {hotFolderStatus || 'Setup...'}
              </span>
            </>
          )}
        </button>
        {/* Hot Folder: folder picker */}
        {hotFolderEnabled && (
          <div className="flex items-center gap-1 mt-0.5">
            <input
              type="text"
              value={hotFolderPath}
              onChange={(e) => setHotFolderPath(e.target.value)}
              placeholder="C:\Photos\Canon\ atau klik Browse..."
              className="flex-1 min-w-0 rounded text-[9px] px-2 py-1"
              style={{ backgroundColor: THEME.bg, border: `1px solid ${THEME.border}`, color: THEME.muted }}
            />
            <button
              onClick={async () => {
                const api = (window as any).saatirilAPI
                if (!api?.selectFolder) { alert('Folder picker tidak tersedia (web mode)'); return }
                const folder = await api.selectFolder(hotFolderPath || '')
                if (folder) {
                  setHotFolderPath(folder)
                  setHotFolderLastFile('') // reset so next photo triggers import
                }
              }}
              className="rounded text-[9px] px-2 py-1 font-bold cursor-pointer shrink-0"
              style={{ backgroundColor: THEME.emerald + '22', color: THEME.emerald, border: `1px solid ${THEME.emerald}` }}
            >
              Browse
            </button>
          </div>
        )}
        {/* EOS Live View button — toggle: FFmpeg captures the EOS Utility /
            Imaging Edge live view window → shown in Saatiril, webcam released */}
        {hotFolderEnabled && (
          <button
            onClick={() => { void captureEosLiveView() }}
            className={`rounded text-[9px] px-2 py-1 font-bold transition-all cursor-pointer w-full mt-0.5 ${
              eosLiveViewActive ? 'scale-[1.02]' : 'hover:bg-white/5'
            }`}
            style={{
              backgroundColor: eosLiveViewActive ? `${THEME.emerald}22` : THEME.bg,
              color: eosLiveViewActive ? THEME.emerald : THEME.muted,
              border: `1px solid ${eosLiveViewActive ? THEME.emerald : THEME.border}`,
            }}
            title={
              eosLiveViewActive
                ? 'Klik untuk menghentikan Live View EOS dan kembali ke webcam.'
                : 'Tangkap window live view kamera (Imaging Edge "Remote" / EOS Utility "Remote Live View") dan tampilkan di sini — webcam dimatikan sementara. ' +
                  'Buka dulu window live view-nya dan jangan biarkan tertutup jendela lain. Klik lagi untuk berhenti.'
            }
          >
            <Monitor className="size-2.5 mr-1 inline" />
            {eosLiveViewActive ? 'EOS Live View Aktif ✓' : 'Live View dari EOS'}
          </button>
        )}
        {/* EOS Live View: the wrong window is showing → pick the right one
            (the capture keeps running until another window was chosen) */}
        {hotFolderEnabled && eosLiveViewActive && (
          <button
            onClick={() => { void captureEosLiveView({ pick: true }) }}
            className="w-full mt-0.5 rounded py-0.5 text-[8px] underline cursor-pointer hover:bg-white/5"
            style={{ color: THEME.muted }}
            title="Kalau yang tampil bukan gambar live view kamera, pilih sendiri window yang benar."
          >
            Bukan window ini? Pilih window lain
          </button>
        )}
        {/* Hot Folder: ratio guide — shows the target aspect ratio */}
        {hotFolderEnabled && (
          <div className="flex items-center gap-2 mt-1 px-2 py-1 rounded" style={{ backgroundColor: THEME.bg, border: `1px solid ${THEME.emerald}55` }}>
            <span className="text-[8px] font-bold" style={{ color: THEME.emerald }}>RATIO:</span>
            {/* Visual ratio indicator — a rectangle showing the target ratio */}
            <div className="relative shrink-0" style={{
              width: aspectRatio > 1 ? '32px' : `${Math.round(24 * aspectRatio)}px`,
              height: aspectRatio > 1 ? `${Math.round(32 / aspectRatio)}px` : '24px',
              border: `2px solid ${THEME.emerald}`,
              backgroundColor: `${THEME.emerald}11`,
            }} />
            <span className="text-[9px] font-bold" style={{ color: THEME.gold }}>
              {config?.ratio || '4:3'}
            </span>
            <span className="text-[7px]" style={{ color: THEME.muted }}>
              Frame loosely — Saatiril auto-crop ke rasio ini
            </span>
          </div>
        )}

        {/* Row 3: Camera mirror toggle (flip horizontal) — mirrors the live
            preview via transform: scaleX(-1). Does NOT affect the captured
            photo (the canvas draw uses the un-mirrored frame). */}
        <button
          onClick={() => setMirror((v) => !v)}
          className={`flex items-center gap-1 rounded-md font-semibold transition-all duration-200 cursor-pointer w-full min-w-0 ${
            compact ? 'px-1 py-0.5 text-[8px]' : 'px-2 py-1.5 text-[10px]'
          } ${mirror ? 'scale-[1.02]' : 'hover:bg-white/5'}`}
          style={{
            backgroundColor: mirror ? `${THEME.gold}22` : THEME.panel,
            color: mirror ? THEME.gold : THEME.muted,
            border: `1px solid ${mirror ? THEME.gold : THEME.border}`,
            boxShadow: mirror ? `0 0 8px ${THEME.gold}22` : 'none',
          }}
          title="Mirror Kamera — balik preview secara horizontal (tidak pengaruhi foto yang disimpan)"
        >
          <FlipHorizontal2 className="size-3" />
          <span className="font-bold">Mirror</span>
          {mirror && (
            <>
              <span style={{ color: THEME.muted }}>•</span>
              <span className={`text-[8px] ${compact ? '' : 'text-[9px]'}`} style={{ color: THEME.gold }}>
                Aktif ✓
              </span>
            </>
          )}
        </button>

        {/* Row 4: Live Mirror broadcast — streams the camera frames at ~10 FPS
            to the /mirror page (opened on a separate device or 2nd monitor) so
            participants can see themselves + the countdown + the photo flash
            without disturbing the operator's panel. Independent of the local
            Mirror toggle (Row 3) which only flips the operator's preview. */}
        <button
          onClick={() => setLiveMirror((v) => !v)}
          className={`flex items-center gap-1 rounded-md font-semibold transition-all duration-200 cursor-pointer w-full min-w-0 ${
            compact ? 'px-1 py-0.5 text-[8px]' : 'px-2 py-1.5 text-[10px]'
          } ${liveMirror ? 'scale-[1.02]' : 'hover:bg-white/5'}`}
          style={{
            backgroundColor: liveMirror ? `${THEME.cyan}22` : THEME.panel,
            color: liveMirror ? THEME.cyan : THEME.muted,
            border: `1px solid ${liveMirror ? THEME.cyan : THEME.border}`,
            boxShadow: liveMirror ? `0 0 8px ${THEME.cyan}22` : 'none',
          }}
          title={`Live Mirror — stream kamera ke layar peserta.

Buka di perangkat lain (tablet / HP / laptop 2 / projector):
  http://<IP-LAPTOP-INI>:81/mirror?channel=${myChannel}
Atau via Caddy gateway:
  http://<IP-LAPTOP-INI>/mirror?channel=${myChannel}&XTransformPort=81

  ?channel=${myChannel}  — saluran kamera ini
  ?flip=0         — nonaktifkan mirror (default: flipped = bercmin)
  ?ip=...         — override IP socket.io

Klik layar untuk fullscreen. Tombol: F = fullscreen, M = flip mirror.`}
        >
          <Cast className="size-3" />
          <span className="font-bold">Live Mirror</span>
          {liveMirror && (
            <>
              <span style={{ color: THEME.muted }}>•</span>
              <span className={`text-[8px] ${compact ? '' : 'text-[9px]'}`} style={{ color: THEME.cyan }}>
                ch{myChannel} ✓
              </span>
            </>
          )}
        </button>

        {/* Live Mirror URL — copy-paste-ready link with the laptop's LAN IP,
            shown ONLY when Live Mirror is ON. Click 'Copy' to copy to
            clipboard; the field is read-only so the operator can also
            manually select + Ctrl+C if needed. */}
        {liveMirror && (
          <>
          <div
            className={`flex items-stretch gap-1 min-w-0 ${compact ? 'mt-1' : 'mt-1.5'}`}
          >
            <input
              type="text"
              readOnly
              value={mirrorUrl}
              placeholder="Memuat URL…"
              onClick={(e) => (e.target as HTMLInputElement).select()}
              className={`flex-1 min-w-0 px-2 rounded-md font-mono bg-[#1a0b2e] text-white border outline-none cursor-text
                ${compact ? 'text-[8px] py-0.5' : 'text-[9px] py-1'}
                ${mirrorCopied ? 'border-[#4ade80]/70' : 'border-[#533485]'}`}
              style={{
                boxShadow: mirrorCopied ? '0 0 6px rgba(74, 222, 128, 0.35)' : 'none',
              }}
              title="URL Live Mirror — klik untuk select all, lalu Ctrl+C"
            />
            <button
              type="button"
              onClick={copyMirrorLink}
              disabled={!mirrorUrl}
              className={`flex items-center justify-center gap-1 rounded-md font-semibold transition-all duration-200 shrink-0 cursor-pointer
                ${compact ? 'px-1.5 py-0.5 text-[8px]' : 'px-2 py-1 text-[9px]'}
                ${mirrorCopied ? 'hover:scale-[1.02]' : 'hover:bg-white/5'}`}
              style={{
                backgroundColor: mirrorCopied ? `${THEME.emerald}22` : THEME.panel,
                color: mirrorCopied ? THEME.emerald : THEME.cyan,
                border: `1px solid ${mirrorCopied ? THEME.emerald : THEME.cyan + '55'}`,
              }}
              title="Salin URL ke clipboard"
            >
              {mirrorCopied ? (
                <>
                  <Check className={compact ? 'size-2.5' : 'size-3'} />
                  <span>Disalin</span>
                </>
              ) : (
                <>
                  <Copy className={compact ? 'size-2.5' : 'size-3'} />
                  <span>Copy</span>
                </>
              )}
            </button>
          </div>

          {/* Buka/Tutup Projector buttons — only in Electron runtime. Opens
              or closes a separate BrowserWindow on the external display
              (HDMI) via Electron IPC. Two buttons side-by-side so the
              user can manually open/close the projector window without
              having to toggle Live Mirror off + on. */}
          {isElectronRuntime && (
            <div className={`flex gap-1 w-full ${compact ? 'mt-1' : 'mt-1.5'}`}>
              <button
                type="button"
                onClick={handleOpenOnProjector}
                disabled={projectorOpening}
                className={`flex items-center justify-center gap-1 rounded-md font-bold transition-all duration-200 flex-1 cursor-pointer
                  ${compact ? 'px-1.5 py-1 text-[9px]' : 'px-2 py-1.5 text-[10px]'}
                  ${projectorOpening ? 'opacity-60 cursor-wait' : 'hover:scale-[1.01]'}`}
                style={{
                  backgroundColor: `${THEME.cyan}22`,
                  color: THEME.cyan,
                  border: `1px solid ${THEME.cyan}55`,
                }}
                title={`Buka window Live Mirror di external display (projector via HDMI).

PRASYARAT:
1. Hubungkan projector via HDMI ke laptop ini.
2. Windows + P → pilih "Extend" (BUKAN Duplicate).
3. Klik tombol ini → Electron otomatis buka window di projector,
   fullscreen + frameless. Window menampilkan live camera +
   countdown saja (tidak ada UI Operator).

Kalau tombol tidak aktif atau muncul error "Tidak ada layar
eksternal" → cek koneksi HDMI + pastikan Windows di mode Extend.`}
              >
                <Monitor className={compact ? 'size-3' : 'size-3.5'} />
                <span>Buka</span>
              </button>
              <button
                type="button"
                onClick={handleCloseProjector}
                disabled={projectorClosing}
                className={`flex items-center justify-center gap-1 rounded-md font-bold transition-all duration-200 flex-1 cursor-pointer
                  ${compact ? 'px-1.5 py-1 text-[9px]' : 'px-2 py-1.5 text-[10px]'}
                  ${projectorClosing ? 'opacity-60 cursor-wait' : 'hover:scale-[1.01]'}`}
                style={{
                  backgroundColor: `${THEME.red}22`,
                  color: THEME.red,
                  border: `1px solid ${THEME.red}55`,
                }}
                title="Tutup window Live Mirror di external display. Window juga otomatis tertutup saat kembali ke halaman depan / membuat project baru."
              >
                <PowerOff className={compact ? 'size-3' : 'size-3.5'} />
                <span>Tutup</span>
              </button>
            </div>
          )}
          </>
        )}
      </div>
    )
  }

  // ── Gridline settings ──────────────────────────────────────────────────────
  const renderGridlineSettings = (compact = false) => {
    const colorSwatches: { id: typeof gridlineColor; color: string; label: string }[] = [
      { id: 'white', color: '#ffffff', label: 'Putih' },
      { id: 'yellow', color: '#facc15', label: 'Kuning' },
      { id: 'red', color: '#ef4444', label: 'Merah' },
      { id: 'cyan', color: '#06b6d4', label: 'Cyan' },
      { id: 'green', color: '#22c55e', label: 'Hijau' },
    ]

    const typeOptions: { id: typeof gridlineType; label: string; icon: React.ReactNode }[] = [
      { id: 'thirds', label: '1/3', icon: <List className="size-3" /> },
      { id: 'quarters', label: '1/4', icon: <List className="size-3" /> },
      { id: 'crosshair', label: '+', icon: <Aperture className="size-3" /> },
      { id: 'diagonal', label: 'X', icon: <Frame className="size-3" /> },
    ]

    return (
      <div className={`flex flex-col gap-1 min-w-0`}>
        <div className="flex items-center justify-between min-w-0">
          <p className={`font-semibold uppercase tracking-widest truncate ${compact ? 'text-[8px]' : 'text-[9px]'}`} style={{ color: THEME.muted }}>
            Gridline
          </p>
          <button
            onClick={() => setGridlineEnabled((v) => !v)}
            className="flex items-center gap-1 cursor-pointer"
            title={gridlineEnabled ? 'Sembunyikan gridline' : 'Tampilkan gridline'}
          >
            <div
              className={`rounded-full transition-all duration-200 ${compact ? 'w-6 h-3.5' : 'w-7 h-4'}`}
              style={{
                backgroundColor: gridlineEnabled ? THEME.gold : THEME.border,
                position: 'relative',
              }}
            >
              <div
                className={`rounded-full bg-white transition-all duration-200 ${compact ? 'size-2.5' : 'size-3'}`}
                style={{
                  position: 'absolute',
                  top: '50%',
                  transform: `translateY(-50%) translateX(${gridlineEnabled ? (compact ? '10px' : '14px') : '1px'})`,
                  transition: 'transform 0.2s ease',
                }}
              />
            </div>
          </button>
        </div>

        {gridlineEnabled && (
          <>
            {/* Grid type selector */}
            <div className="flex flex-wrap gap-1">
              {typeOptions.map((t) => (
                <button
                  key={t.id}
                  onClick={() => setGridlineType(t.id)}
                  className={`flex items-center justify-center gap-0.5 rounded-md font-semibold transition-all duration-200 cursor-pointer min-w-0 ${
                    compact ? 'px-1 py-0.5 text-[8px]' : 'px-2 py-1.5 text-[10px]'
                  } ${gridlineType === t.id ? 'scale-105' : 'hover:bg-white/5'}`}
                  style={{
                    backgroundColor: gridlineType === t.id ? `${THEME.gold}33` : THEME.panel,
                    color: gridlineType === t.id ? THEME.gold : THEME.muted,
                    border: `1px solid ${gridlineType === t.id ? THEME.gold : THEME.border}`,
                  }}
                  title={t.label}
                >
                  {t.icon}
                  <span>{t.label}</span>
                </button>
              ))}
            </div>

            {/* Thickness selector */}
            <div className="flex items-center gap-1.5">
              <span className={`font-medium ${compact ? 'text-[8px]' : 'text-[9px]'}`} style={{ color: THEME.muted }}>
                Ketebalan
              </span>
              <div className="flex gap-1">
                {[1, 2, 3].map((t) => (
                  <button
                    key={t}
                    onClick={() => setGridlineThickness(t as 1 | 2 | 3)}
                    className={`flex items-center justify-center rounded-md transition-all duration-200 cursor-pointer ${
                      compact ? 'w-6 h-5' : 'w-7 h-6'
                    }`}
                    style={{
                      backgroundColor: gridlineThickness === t ? `${THEME.gold}33` : THEME.panel,
                      border: `1px solid ${gridlineThickness === t ? THEME.gold : THEME.border}`,
                    }}
                    title={`Ketebalan ${t}`}
                  >
                    <div
                      className="rounded-full"
                      style={{
                        backgroundColor: gridlineThickness === t ? THEME.gold : THEME.muted,
                        width: `${t * 2 + 1}px`,
                        height: `${t * 2 + 1}px`,
                      }}
                    />
                  </button>
                ))}
              </div>
            </div>

            {/* Color selector */}
            <div className="flex items-center gap-1.5">
              <span className={`font-medium ${compact ? 'text-[8px]' : 'text-[9px]'}`} style={{ color: THEME.muted }}>
                Warna
              </span>
              <div className="flex gap-1">
                {colorSwatches.map((c) => (
                  <button
                    key={c.id}
                    onClick={() => setGridlineColor(c.id)}
                    className={`rounded-full transition-all duration-200 cursor-pointer ${
                      compact ? 'size-4' : 'size-5'
                    }`}
                    style={{
                      backgroundColor: c.color,
                      border: `2px solid ${gridlineColor === c.id ? THEME.gold : 'transparent'}`,
                      boxShadow: gridlineColor === c.id ? `0 0 6px ${c.color}66` : 'none',
                      opacity: gridlineColor === c.id ? 1 : 0.5,
                    }}
                    title={c.label}
                  />
                ))}
              </div>
            </div>
          </>
        )}
      </div>
    )
  }

  // ── Operator queue with search (photoshoot mode) ────────────────────────
  const renderOpSearch = (compact = false) => {
    if (!photoshoot) return null
    return (
      <Card
        className="shrink-0 border rounded-lg overflow-hidden min-w-0"
        style={{ backgroundColor: THEME.card, borderColor: THEME.gold }}
      >
        <CardContent className={compact ? 'p-1.5 space-y-1 min-w-0' : 'p-2.5 space-y-2'}>
          <div className="flex items-center justify-between min-w-0">
            <p
              className="text-[9px] font-semibold uppercase tracking-widest truncate"
              style={{ color: THEME.gold }}
            >
              <List className="size-3 inline mr-1" />
              Antre dari MC ({opQueue.length})
            </p>
          </div>

          <div className="relative">
            <Search className="absolute left-2 top-1/2 -translate-y-1/2 size-3.5" style={{ color: THEME.muted }} />
            <Input
              placeholder="Cari NIM / Nama di antrean..."
              value={opSearchQuery}
              onChange={(e) => setOpSearchQuery(e.target.value)}
              className={`pl-7 border-[#533485] bg-[#2a164a] text-white placeholder:text-[#533485] focus-visible:border-[#d4af37] focus-visible:ring-[#d4af37]/30 ${compact ? 'h-7 text-[11px]' : 'h-8 text-xs'}`}
            />
          </div>

          {opQueue.length === 0 ? (
            <p className={`text-center ${compact ? 'text-[9px] py-1' : 'text-[10px] py-1.5'}`} style={{ color: THEME.muted }}>
              {opSearchQuery.trim() ? 'Tidak ditemukan di antrean' : 'Belum ada peserta dikirim MC'}
            </p>
          ) : (
            <div
              className={`overflow-y-auto rounded-md border ${compact ? 'max-h-32' : 'max-h-48'}`}
              style={{ borderColor: THEME.border }}
            >
              {opSearchResults.map((student) => (
                <button
                  key={student.id}
                  onClick={() => {
                    if (!sending) {
                      setOpCurrentTarget(student)
                      setOpSearchQuery('')
                    }
                  }}
                  className={`w-full flex items-center gap-1.5 px-2 text-left transition-colors hover:bg-white/5 cursor-pointer ${compact ? 'py-1' : 'py-1.5'} ${opCurrentTarget?.id === student.id ? 'bg-[#d4af37]/10' : ''}`}
                  style={{
                    borderBottom: `1px solid ${THEME.border}44`,
                    borderLeft: opCurrentTarget?.id === student.id ? `3px solid ${THEME.gold}` : `3px solid transparent`,
                  }}
                >
                  <span className={`font-mono truncate shrink-0 ${compact ? 'text-[9px] w-12' : 'text-[10px] w-14'}`} style={{ color: THEME.muted }}>
                    {student.nim}
                  </span>
                  <span className={`font-medium truncate flex-1 ${compact ? 'text-[10px]' : 'text-[11px]'}`} style={{ color: opCurrentTarget?.id === student.id ? THEME.gold : '#ffffff' }}>
                    {student.nama}
                  </span>
                  {opCurrentTarget?.id === student.id && (
                    <Camera className="size-3 shrink-0" style={{ color: THEME.gold }} />
                  )}
                </button>
              ))}
            </div>
          )}
        </CardContent>
      </Card>
    )
  }

  // ── Gridline color map ────────────────────────────────────────────────────
  const GRIDLINE_COLORS: Record<string, { stroke: string; opacity: number }> = {
    white:  { stroke: '#ffffff', opacity: 0.25 },
    yellow: { stroke: '#facc15', opacity: 0.35 },
    red:    { stroke: '#ef4444', opacity: 0.35 },
    cyan:   { stroke: '#06b6d4', opacity: 0.35 },
    green:  { stroke: '#22c55e', opacity: 0.35 },
  }

  // ── Gridline SVG renderer ─────────────────────────────────────────────────
  const renderGridlineSVG = () => {
    const { stroke, opacity } = GRIDLINE_COLORS[gridlineColor] || GRIDLINE_COLORS.white
    const sw = gridlineThickness * 0.15 // stroke width in viewBox units (0.15, 0.3, 0.45)
    const commonProps = { stroke, strokeWidth: sw, opacity, fill: 'none' }

    switch (gridlineType) {
      case 'thirds':
        return (
          <>
            <line x1="33.333" y1="0" x2="33.333" y2="100" {...commonProps} />
            <line x1="66.666" y1="0" x2="66.666" y2="100" {...commonProps} />
            <line x1="0" y1="33.333" x2="100" y2="33.333" {...commonProps} />
            <line x1="0" y1="66.666" x2="100" y2="66.666" {...commonProps} />
          </>
        )
      case 'quarters':
        return (
          <>
            <line x1="25" y1="0" x2="25" y2="100" {...commonProps} />
            <line x1="50" y1="0" x2="50" y2="100" {...commonProps} />
            <line x1="75" y1="0" x2="75" y2="100" {...commonProps} />
            <line x1="0" y1="25" x2="100" y2="25" {...commonProps} />
            <line x1="0" y1="50" x2="100" y2="50" {...commonProps} />
            <line x1="0" y1="75" x2="100" y2="75" {...commonProps} />
          </>
        )
      case 'crosshair':
        return (
          <>
            <line x1="50" y1="0" x2="50" y2="100" {...commonProps} />
            <line x1="0" y1="50" x2="100" y2="50" {...commonProps} />
            {/* Center circle */}
            <circle cx="50" cy="50" r="8" {...commonProps} />
            <circle cx="50" cy="50" r="20" {...commonProps} strokeDasharray="2 2" />
            {/* Small tick marks */}
            <line x1="50" y1="0" x2="50" y2="5" {...commonProps} strokeWidth={sw * 2} />
            <line x1="50" y1="95" x2="50" y2="100" {...commonProps} strokeWidth={sw * 2} />
            <line x1="0" y1="50" x2="5" y2="50" {...commonProps} strokeWidth={sw * 2} />
            <line x1="95" y1="50" x2="100" y2="50" {...commonProps} strokeWidth={sw * 2} />
          </>
        )
      case 'diagonal':
        return (
          <>
            {/* Diagonal lines + thirds */}
            <line x1="0" y1="0" x2="100" y2="100" {...commonProps} />
            <line x1="100" y1="0" x2="0" y2="100" {...commonProps} />
            <line x1="33.333" y1="0" x2="33.333" y2="100" {...commonProps} opacity={opacity * 0.5} />
            <line x1="66.666" y1="0" x2="66.666" y2="100" {...commonProps} opacity={opacity * 0.5} />
            <line x1="0" y1="33.333" x2="100" y2="33.333" {...commonProps} opacity={opacity * 0.5} />
            <line x1="0" y1="66.666" x2="100" y2="66.666" {...commonProps} opacity={opacity * 0.5} />
          </>
        )
      default:
        return null
    }
  }

  // ── Shared camera view component ─────────────────────────────────────────
  const renderCameraView = () => (
    <div
      className="relative rounded-xl overflow-hidden border-2"
      style={{
        width: cameraDims.width > 0 ? cameraDims.width : undefined,
        height: cameraDims.height > 0 ? cameraDims.height : undefined,
        borderColor: hasActiveTarget ? THEME.gold : THEME.border,
        boxShadow: hasActiveTarget ? `0 0 16px ${THEME.gold}15` : 'none',
        backgroundColor: '#000000',
      }}
    >
      <video
        ref={videoRef}
        autoPlay
        playsInline
        muted
        className="absolute inset-0 w-full h-full object-cover"
        style={{
          filter: cssFilter !== 'none' ? cssFilter : undefined,
          transform: mirror ? 'scaleX(-1)' : undefined,
          display: eosLiveViewMjpegUrl ? 'none' : 'block',
        }}
      />
      {/* EOS/Imaging Edge live view — MJPEG stream served by the main process (FFmpeg gdigrab).
          Only the live display area of the captured window is shown: the camera software's
          own interface around it (window title, panels, letterbox) is static frame to frame
          and is measured away on the live frames. The mirror transform sits on the wrapper,
          not the oversized <img>, so the picture flips around the middle of the frame like
          the webcam does. */}
      {eosLiveViewMjpegUrl && (
        <div
          className="absolute inset-0"
          style={{ transform: mirror ? 'scaleX(-1)' : undefined, zIndex: 1 }}
        >
          <img
            ref={eosLiveImgRef}
            src={eosLiveViewMjpegUrl}
            alt="EOS Live View"
            crossOrigin="anonymous"
            draggable={false}
            onLoad={runEosCropDetection}
            className={eosCrop ? 'absolute' : 'absolute inset-0 w-full h-full object-cover'}
            style={{
              ...(eosCrop
                ? eosCropStyle(eosCrop, cameraDims.width > 0 && cameraDims.height > 0
                  ? cameraDims.width / cameraDims.height
                  : aspectRatio)
                : undefined),
              filter: cssFilter !== 'none' ? cssFilter : undefined,
            }}
          />
        </div>
      )}

      {frameData && (
        <img
          src={frameData}
          alt="Frame overlay"
          className="absolute inset-0 w-full h-full object-fill pointer-events-none"
          style={{ zIndex: 5 }}
        />
      )}

      {/* Gridline overlay */}
      {gridlineEnabled && (
        <svg
          className="absolute inset-0 w-full h-full pointer-events-none"
          style={{ zIndex: 6 }}
          viewBox="0 0 100 100"
          preserveAspectRatio="none"
        >
          {renderGridlineSVG()}
        </svg>
      )}

      {/* Timer countdown overlay */}
      {effectiveTimerCountdown > 0 && (
        <div className="absolute inset-0 flex items-center justify-center pointer-events-none" style={{ zIndex: 15 }}>
          <div className="flex items-center justify-center" style={{
            width: isMobile ? '80px' : '120px',
            height: isMobile ? '80px' : '120px',
            borderRadius: '50%',
            backgroundColor: `${THEME.bg}cc`,
            border: `4px solid ${THEME.gold}`,
            boxShadow: `0 0 40px ${THEME.gold}66, 0 0 80px ${THEME.gold}33`,
          }}>
            <span className="font-bold" style={{
              color: THEME.gold,
              fontSize: isMobile ? '36px' : '56px',
              textShadow: `0 0 20px ${THEME.gold}88`,
            }}>
              {effectiveTimerCountdown}
            </span>
          </div>
        </div>
      )}

      {/* Palm trigger indicator */}
      {palmTriggerEnabled && palm.isRunning && (
        <div className="absolute top-2 right-2 flex items-center gap-1.5 pointer-events-none" style={{ zIndex: 10 }}>
          <div className="flex items-center gap-1 rounded-full px-2 py-1" style={{
            backgroundColor: palm.palmState === 'triggered' ? '#22c55e88' : palm.palmState === 'confirmed' ? '#22c55e88' : palm.palmState === 'hand_detected' ? '#d4af3788' : 'rgba(0,0,0,0.7)',
            border: `1px solid ${palm.palmState === 'triggered' ? '#22c55e' : palm.palmState === 'confirmed' ? '#22c55e' : palm.palmState === 'hand_detected' ? THEME.gold : THEME.border}`,
          }}>
            <Hand className={`size-3 ${palm.palmState === 'hand_detected' ? 'animate-pulse' : ''}`} style={{ color: palm.palmState === 'triggered' ? '#4ade80' : palm.palmState === 'confirmed' ? '#4ade80' : palm.palmState === 'hand_detected' ? THEME.gold : THEME.muted }} />
            <span className="text-[10px] font-bold" style={{ color: palm.palmState === 'confirmed' ? '#4ade80' : THEME.muted }}>
              {palm.palmState === 'triggered' ? 'Timer ✓' : palm.palmState === 'confirmed' ? 'Siap ✓' : palm.palmState === 'hand_detected' ? 'Tangan...' : 'Tangan'}
            </span>
          </div>
        </div>
      )}

      {/* AI detection indicator */}
      {effectiveShutterMode === 'ai' && ai.isRunning && (
        <div className="absolute top-2 right-2 flex items-center gap-1.5 pointer-events-none" style={{ zIndex: 10 }}>
          <div className="flex items-center gap-1 rounded-full px-2 py-1" style={{
            backgroundColor: ai.momentState !== 'idle' ? '#d4af3788' : 'rgba(0,0,0,0.7)',
            border: `1px solid ${ai.momentState !== 'idle' ? THEME.gold : THEME.border}`,
          }}>
            <Sparkles className={`size-3 ${ai.momentState !== 'idle' ? 'animate-pulse' : ''}`} style={{ color: ai.momentState !== 'idle' ? THEME.gold : THEME.muted }} />
            <span className="text-[10px] font-bold" style={{ color: ai.momentState !== 'idle' ? THEME.gold : THEME.muted }}>
              AI {ai.posesDetected > 0 ? `(${ai.posesDetected})` : ''}
            </span>
          </div>
        </div>
      )}

      {/* Flash overlay */}
      <div
        ref={flashRef}
        className="absolute inset-0 transition-opacity duration-150 pointer-events-none"
        style={{
          backgroundColor: '#ffffff',
          opacity: flashVisible ? 0.85 : 0,
          zIndex: 20,
        }}
      />

      {/* NO CAMERA SIGNAL */}
      {!cameraAvailable && (
        <div className="absolute inset-0 flex flex-col items-center justify-center gap-2 bg-black/80" style={{ zIndex: 8 }}>
          <VideoOff className={isMobile ? 'size-8' : 'size-12'} style={{ color: THEME.border }} />
          <p className={`font-semibold tracking-wider ${isMobile ? 'text-xs' : 'text-sm'}`} style={{ color: THEME.muted }}>
            NO CAMERA SIGNAL
          </p>
          <p className="text-[10px]" style={{ color: THEME.border }}>
            Pastikan kamera terhubung dan izin diberikan
          </p>
        </div>
      )}

      {/* Aspect ratio & frame badges */}
      <div className="absolute top-2 left-2 flex gap-1.5" style={{ zIndex: 10 }}>
        <Badge className="text-[9px] px-1.5 py-0.5 border-0" style={{ backgroundColor: 'rgba(0,0,0,0.6)', color: THEME.muted }}>
          {config?.ratio ?? '4:3'}
        </Badge>
        {frameData && (
          <Badge className="text-[9px] px-1.5 py-0.5 border-0" style={{ backgroundColor: 'rgba(0,0,0,0.6)', color: THEME.gold }}>
            <Frame className="size-2.5 mr-0.5" />Frame
          </Badge>
        )}
        {gridlineEnabled && (
          <Badge className="text-[9px] px-1.5 py-0.5 border-0" style={{ backgroundColor: 'rgba(0,0,0,0.6)', color: GRIDLINE_COLORS[gridlineColor]?.stroke ?? '#ffffff' }}>
            <Grid3x3 className="size-2.5 mr-0.5" />{gridlineType === 'thirds' ? '1/3' : gridlineType === 'quarters' ? '1/4' : gridlineType === 'crosshair' ? '+' : 'X'}
          </Badge>
        )}
      </div>

      {/* Mobile: Switch camera button */}
      {isMobile && videoDevices.length > 1 && (
        <button
          onClick={handleSwitchCamera}
          className="absolute top-2 right-2 flex items-center justify-center w-9 h-9 rounded-full bg-black/60 backdrop-blur-sm cursor-pointer active:scale-95 transition-transform"
          style={{ zIndex: 10 }}
          title="Ganti kamera"
        >
          <SwitchCamera className="size-4" style={{ color: THEME.gold }} />
        </button>
      )}

      <canvas ref={canvasRef} className="hidden" />
    </div>
  )

  // ── Capture button (shared) ──────────────────────────────────────────────
  const renderCaptureButton = (size: 'normal' | 'large' | 'xl' = 'normal') => {
    const btnClass = size === 'xl'
      ? 'w-full h-16 sm:h-20 text-lg sm:text-xl font-bold cursor-pointer rounded-xl transition-all duration-200 active:scale-[0.97] shadow-lg'
      : size === 'large'
        ? 'w-full h-14 text-base font-bold cursor-pointer rounded-lg transition-all duration-200 active:scale-[0.97]'
        : 'w-full h-12 text-sm font-bold cursor-pointer rounded-lg transition-all duration-200 hover:scale-[1.01] active:scale-[0.99]'
    // Icon size scales with button size so the shutter is easy to hit
    const iconCls = size === 'xl' ? 'size-6 sm:size-7' : 'size-4'

    if (capturePhase === 'standby') {
      return (
        <Button disabled className={`${btnClass} cursor-not-allowed`} style={{ backgroundColor: THEME.panel, color: THEME.muted, border: `2px solid ${THEME.border}`, opacity: 0.6 }}>
          <Aperture className={`${iconCls} mr-2`} />STANDBY
        </Button>
      )
    }

    // Timer is counting down — show cancel button
    if (effectiveTimerCountdown > 0) {
      return (
        <Button onClick={handleCaptureButtonClick} className={btnClass} style={{
          backgroundColor: '#ef4444',
          color: '#ffffff',
          border: '2px solid #ef4444',
          boxShadow: '0 0 30px #ef444444, 0 0 60px #ef444422',
        }}>
          <X className={`${iconCls} mr-2`} />BATAL ({effectiveTimerCountdown}s)
        </Button>
      )
    }

    if (capturePhase === 'ready-1') {
      const isAutoMode = effectiveShutterMode === 'ai'
      const isTimer = isTimerMode(effectiveShutterMode)

      if (isAutoMode) {
        // AI auto-capture mode: show status button
        const isDetecting = ai.isRunning
        return (
          <Button disabled className={`${btnClass} cursor-default`} style={{
            backgroundColor: isDetecting ? '#22c55e33' : THEME.panel,
            color: isDetecting ? '#4ade80' : THEME.muted,
            border: `2px solid ${isDetecting ? '#22c55e' : THEME.border}`,
          }}>
            {isDetecting ? <Loader2 className={`${iconCls} mr-2 animate-spin`} /> : <Aperture className={`${iconCls} mr-2`} />}
            {isDetecting ? 'AI Mendeteksi Pose...' : 'AI Loading...'}
          </Button>
        )
      }

      if (isTimer) {
        return (
          <Button onClick={handleCaptureButtonClick} className={btnClass} style={{
            backgroundColor: THEME.gold,
            color: THEME.bg,
            border: `2px solid ${THEME.gold}`,
            boxShadow: `0 0 30px ${THEME.gold}44, 0 0 60px ${THEME.gold}22`,
          }}>
            <Timer className={`${iconCls} mr-2`} />
            {photoshoot ? `FOTO (${getTimerDuration(effectiveShutterMode)}s)` : `FOTO 1 — TOGA (${getTimerDuration(effectiveShutterMode)}s)`}
          </Button>
        )
      }

      // Manual mode
      return (
        <Button onClick={handleCaptureButtonClick} className={btnClass} style={photoshoot
          ? { backgroundColor: '#4ade80', color: '#1a0b2e', border: '2px solid #4ade80', boxShadow: '0 0 30px #4ade8044, 0 0 60px #4ade8022' }
          : { backgroundColor: THEME.gold, color: THEME.bg, border: `2px solid ${THEME.gold}`, boxShadow: `0 0 30px ${THEME.gold}44, 0 0 60px ${THEME.gold}22` }
        }>
          <Camera className={`${iconCls} mr-2`} />{photoshoot ? 'FOTO' : 'FOTO 1 — TOGA'}
        </Button>
      )
    }

    if (capturePhase === 'ready-2') {
      const isAutoMode = effectiveShutterMode === 'ai'
      const isTimer = isTimerMode(effectiveShutterMode)

      if (isAutoMode) {
        const isDetecting = ai.isRunning
        return (
          <Button disabled className={`${btnClass} cursor-default`} style={{
            backgroundColor: isDetecting ? '#22c55e33' : THEME.panel,
            color: isDetecting ? '#4ade80' : THEME.muted,
            border: `2px solid ${isDetecting ? '#22c55e' : THEME.border}`,
          }}>
            {isDetecting ? <Loader2 className={`${iconCls} mr-2 animate-spin`} /> : <Aperture className={`${iconCls} mr-2`} />}
            AI Mendeteksi Ijazah...
          </Button>
        )
      }

      if (isTimer) {
        return (
          <Button onClick={handleCaptureButtonClick} className={btnClass} style={{
            backgroundColor: THEME.gold,
            color: THEME.bg,
            border: `2px solid ${THEME.gold}`,
            boxShadow: `0 0 30px ${THEME.gold}44, 0 0 60px ${THEME.gold}22`,
          }}>
            <Timer className={`${iconCls} mr-2`} />
            FOTO 2 — IJAZAH ({getTimerDuration(effectiveShutterMode)}s)
          </Button>
        )
      }

      return (
        <Button onClick={handleCaptureButtonClick} className={btnClass} style={{ backgroundColor: '#22c55e', color: '#ffffff', border: '2px solid #22c55e', boxShadow: '0 0 30px #22c55e44, 0 0 60px #22c55e22' }}>
          <Camera className={`${iconCls} mr-2`} />FOTO 2 — IJAZAH
        </Button>
      )
    }

    if (capturePhase === 'sending') {
      return (
        <Button disabled className={`${btnClass} cursor-not-allowed`} style={{ backgroundColor: THEME.panel, color: THEME.muted, border: `2px solid ${THEME.border}` }}>
          <Loader2 className={`${iconCls} mr-2 animate-spin`} />MENGIRIM...
        </Button>
      )
    }

    return null
  }

  // ── Queue list (shared) ──────────────────────────────────────────────────
  // Matches MC panel's minimalist style: number + name + small dot indicator
  const renderQueueList = (compact = false) => (
    <Card
      className="flex-1 min-h-0 border rounded-lg overflow-hidden flex flex-col min-w-0"
      style={{ backgroundColor: THEME.card, borderColor: THEME.border }}
    >
      <div
        className="shrink-0 flex items-center justify-between px-1.5 py-1.5 min-w-0"
        style={{ borderBottom: `1px solid ${THEME.border}` }}
      >
        <div className="flex items-center gap-1 min-w-0">
          <h3 className="text-[10px] font-semibold shrink-0" style={{ color: '#ffffff' }}>
            Antrean
          </h3>
          <span
            className="text-[10px] font-bold px-1 py-0 rounded-full shrink-0"
            style={{
              backgroundColor: remainingCount > 10 ? `${THEME.red}33` : remainingCount > 0 ? `${THEME.gold}33` : `${THEME.border}44`,
              color: remainingCount > 10 ? THEME.red : remainingCount > 0 ? THEME.gold : THEME.muted,
              border: `1px solid ${remainingCount > 10 ? `${THEME.red}55` : remainingCount > 0 ? `${THEME.gold}55` : THEME.border}`,
            }}
          >
            {remainingCount}
          </span>
        </div>
        {!channel && channelCount(mode) > 1 ? (
          /* ── Jalur dropdown (single-panel layout, dual mode) ──
             When this OperatorPanel is rendered ONCE (no `channel` prop) but
             the project is dual mode, let the user pick which Jalur to view.
             Calls setMyChannel. In the admin's dual 50/50 layout, each
             OperatorPanel has channel={1}/{2} fixed → this branch is skipped
             (the fixed label below shows instead). */
          <select
            value={storeChannel}
            onChange={(e) => setMyChannel(Number(e.target.value))}
            className="text-[9px] shrink-0 cursor-pointer rounded-md px-1 py-0.5"
            style={{ backgroundColor: `${THEME.border}33`, color: THEME.gold, border: `1px solid ${THEME.border}` }}
            title="Pilih Jalur (channel)"
          >
            {Array.from({ length: channelCount(mode) }, (_, i) => i + 1).map((ch) => (
              <option key={ch} value={ch}>Jalur {ch}</option>
            ))}
          </select>
        ) : (
          <span className="text-[9px] shrink-0" style={{ color: THEME.muted }}>Ch.{myChannel}</span>
        )}
      </div>

      <ScrollArea className="flex-1 min-h-0">
        <div className="flex flex-col">
          {channelStudents.length === 0 ? (
            <div className="flex items-center justify-center py-8">
              <p className="text-xs" style={{ color: THEME.muted }}>Tidak ada peserta</p>
            </div>
          ) : (
            channelStudents.map((student, idx) => {
              const isActive = student.status === `active_${myChannel}`
              const isNext = student.id === nextPending?.id && student.status === 'pending'

              // Minimalist row: number + name + status dot — matches MC panel style
              return (
                <div
                  key={student.id}
                  ref={isActive ? activeRowRef : isNext ? nextRowRef : undefined}
                  className="flex items-center gap-1 px-1.5 py-1 transition-colors duration-200 min-w-0"
                  style={getRowStyle(student)}
                >
                  <span className="text-[9px] font-mono w-3 shrink-0 text-center" style={{ color: THEME.muted }}>
                    {idx + 1}
                  </span>
                  <span
                    className={`text-[10px] font-medium truncate flex-1 min-w-0 ${student.status === 'done' ? 'line-through' : ''}`}
                    style={{
                      color: isActive ? THEME.gold : student.status === 'sent' ? THEME.cyan : student.status === 'done' ? THEME.muted : '#ffffff',
                    }}
                  >
                    {student.nama}
                  </span>
                  {renderStatusDot(student.status)}
                </div>
              )
            })
          )}
        </div>
      </ScrollArea>
    </Card>
  )

  
  // ── Monitor Lock: prevents accidental clicks (view-only mode) ──
  const renderMonitorLock = () => {
    if (!monitorLocked) return null
    return (
      <div
        style={{
          position: 'fixed' as const, top: 0, left: 0, right: 0, bottom: 0,
          backgroundColor: 'rgba(26, 11, 46, 0.85)',
          zIndex: 9999,
          display: 'flex' as const, flexDirection: 'column' as const,
          alignItems: 'center' as const, justifyContent: 'center' as const,
          gap: '16px', cursor: 'pointer' as const,
        }}
        onClick={() => setMonitorLocked(false)}
      >
        <div style={{ fontSize: '48px' }}>🔒</div>
        <div style={{ fontSize: '20px', fontWeight: 'bold' as const, color: '#d4af37' }}>MODE MONITOR</div>
        <div style={{ fontSize: '12px', color: '#c4b5fd', textAlign: 'center' as const, maxWidth: '280px' }}>
          Layar terkunci. Klik untuk membuka kunci.
        </div>
        <button
          style={{ marginTop: '8px', padding: '10px 24px', background: '#d4af37', color: '#1a0b2e', border: 'none', borderRadius: '8px', fontSize: '14px', fontWeight: 'bold' as const, cursor: 'pointer' as const }}
          onClick={(e) => { e.stopPropagation(); setMonitorLocked(false) }}
        >🔓 BUKA KUNCI</button>
      </div>
    )
  }

  const renderLockToggle = () => (
    <button
      onClick={() => setMonitorLocked(!monitorLocked)}
      style={{
        position: 'fixed' as const, top: 8, right: 8, zIndex: 10000,
        background: monitorLocked ? '#4ade80' : '#2a164a',
        color: monitorLocked ? '#1a0b2e' : '#c4b5fd',
        border: monitorLocked ? '1px solid #4ade80' : '1px solid #533485',
        borderRadius: '6px', padding: '4px 10px',
        fontSize: '10px', fontWeight: 'bold' as const, cursor: 'pointer' as const,
      }}
      title={monitorLocked ? 'Buka kunci' : 'Kunci layar'}
    >
      {monitorLocked ? '🔓 Terkunci' : '🔒 Kunci'}
    </button>
  )

// ── Main render ──────────────────────────────────────────────────────────
  if (!currentProject) {
    return (
      <div className="flex items-center justify-center h-full" style={{ backgroundColor: THEME.bg, color: THEME.muted }}>
        <div className="flex flex-col items-center gap-3">
          <Loader2 className="size-8 animate-spin" style={{ color: THEME.gold }} />
          <p className="text-sm opacity-60">Memuat proyek...</p>
        </div>
      </div>
    )
  }

  // ── Floating toolbar toggle button ──────────────────────────────────────
  const renderToolbarButton = (
    icon: React.ReactNode,
    label: string,
    isActive: boolean,
    onClick: () => void,
    badge?: React.ReactNode,
  ) => (
    <button
      onClick={onClick}
      className="flex items-center gap-1 rounded-lg px-1.5 py-1.5 text-[10px] font-semibold uppercase tracking-wider transition-all duration-200 cursor-pointer min-w-0"
      style={{
        backgroundColor: isActive ? `${THEME.gold}22` : THEME.panel,
        color: isActive ? THEME.gold : THEME.muted,
        border: `1px solid ${isActive ? THEME.gold : THEME.border}`,
        boxShadow: isActive ? `0 0 8px ${THEME.gold}22` : 'none',
      }}
      title={label}
    >
      {icon}
      <span className="truncate max-w-[50px]">{label}</span>
      {badge}
    </button>
  )

  // ── MOBILE LAYOUT ────────────────────────────────────────────────────────
  if (isMobile) {
    return (
      <div className="flex flex-col h-full touch-no-select" style={{ backgroundColor: THEME.bg }}>

        {/* ── Camera Zone ────────────────────────────────────────────────── */}
        <div
          ref={cameraZoneRef}
          className="flex-1 flex items-center justify-center min-h-0 p-1 relative"
        >
          {renderCameraView()}

          {/* ── Floating Toolbar (top-right of camera view) ──────────────── */}
          <div
            className="absolute top-2 right-2 z-20 flex items-center gap-1 rounded-xl px-1.5 py-1"
            style={{
              backgroundColor: `${THEME.panel}dd`,
              border: `1px solid ${THEME.border}`,
              backdropFilter: 'blur(12px)',
            }}
          >
            {renderToolbarButton(
              <Camera className="size-3" />,
              'Shutter',
              showShutterPanel,
              () => { setShowShutterPanel((v) => !v); setShowGridlinePanel(false); setShowQueueOnMobile(false) },
              shutterMode !== 'manual' ? (
                <span className="text-[8px] font-bold px-1 py-0.5 rounded-full" style={{ backgroundColor: `${THEME.gold}33`, color: THEME.gold, border: `1px solid ${THEME.gold}55` }}>
                  {shutterMode === 'ai' ? 'AI' : getTimerDuration(shutterMode) + 's'}
                </span>
              ) : undefined,
            )}
            {renderToolbarButton(
              <Grid3x3 className="size-3" />,
              'Grid',
              showGridlinePanel,
              () => { setShowGridlinePanel((v) => !v); setShowShutterPanel(false); setShowQueueOnMobile(false) },
              gridlineEnabled ? (
                <span className="text-[8px] font-bold px-1 py-0.5 rounded-full" style={{ backgroundColor: `${THEME.gold}33`, color: THEME.gold, border: `1px solid ${THEME.gold}55` }}>
                  {gridlineType === 'thirds' ? '⅓' : gridlineType === 'quarters' ? '¼' : '+'}
                </span>
              ) : undefined,
            )}
            {renderToolbarButton(
              <List className="size-3" />,
              'Antrean',
              showQueueOnMobile,
              () => { setShowQueueOnMobile((v) => !v); setShowShutterPanel(false); setShowGridlinePanel(false) },
              remainingCount > 0 ? (
                <span className="text-[8px] font-bold px-1 py-0.5 rounded-full" style={{
                  backgroundColor: remainingCount > 10 ? `${THEME.red}33` : `${THEME.gold}33`,
                  color: remainingCount > 10 ? THEME.red : THEME.gold,
                  border: `1px solid ${remainingCount > 10 ? `${THEME.red}55` : `${THEME.gold}55`}`,
                }}>
                  {remainingCount}
                </span>
              ) : undefined,
            )}
          </div>
        </div>

        {/* ── Capture Button (centered, directly below camera view) ─────── */}
        <div
          className="shrink-0 w-full px-3 py-2 border-t"
          style={{
            backgroundColor: `${THEME.panel}ee`,
            borderColor: THEME.border,
            backdropFilter: 'blur(12px)',
          }}
        >
          <div className="mx-auto w-full max-w-md">
            {renderCaptureButton('xl')}
          </div>
        </div>

        {/* ── Bottom Control Bar ──────────────────────────────────────────── */}
        <div
          className="shrink-0 border-t safe-bottom"
          style={{
            backgroundColor: `${THEME.panel}ee`,
            borderColor: THEME.border,
            backdropFilter: 'blur(12px)',
          }}
        >
          {/* Target info row */}
          <div className="flex items-center gap-2 px-3 py-2">
            <div
              className="shrink-0 flex items-center justify-center w-8 h-8 rounded-full border-2"
              style={{
                backgroundColor: THEME.bg,
                borderColor: hasActiveTarget ? THEME.gold : THEME.border,
              }}
            >
              <User className="size-3.5" style={{ color: hasActiveTarget ? THEME.gold : THEME.border }} />
            </div>

            <div className="flex-1 min-w-0">
              {hasActiveTarget ? (
                <div className="flex items-center gap-2">
                  <div className="min-w-0">
                    <p className="text-sm font-bold leading-tight truncate" style={{ color: '#ffffff' }}>
                      {opCurrentTarget.nama}
                    </p>
                    <p className="text-[10px] font-mono" style={{ color: THEME.muted }}>
                      {opCurrentTarget.nim}
                    </p>
                  </div>
                  <Badge
                    className={`text-[9px] px-1.5 py-0.5 shrink-0 ${hasActiveTarget && !sending ? 'animate-pulse' : ''}`}
                    style={{
                      backgroundColor:
                        capturePhase === 'ready-1' ? `${THEME.gold}33`
                          : capturePhase === 'ready-2' ? '#22c55e33'
                            : capturePhase === 'sending' ? `${THEME.border}66`
                              : `${THEME.border}44`,
                      color:
                        capturePhase === 'ready-1' ? THEME.gold
                          : capturePhase === 'ready-2' ? '#4ade80'
                            : THEME.muted,
                      border: `1px solid ${capturePhase === 'ready-1' ? `${THEME.gold}66` : capturePhase === 'ready-2' ? '#22c55e66' : THEME.border}`,
                    }}
                  >
                    {capturePhase === 'sending' && <Loader2 className="size-2.5 mr-0.5 animate-spin" />}
                    {capturePhase === 'ready-1' && <Camera className="size-2.5 mr-0.5" />}
                    {capturePhase === 'ready-2' && <CheckCircle2 className="size-2.5 mr-0.5" />}
                    {capturePhase === 'standby' && <Clock className="size-2.5 mr-0.5" />}
                    {progressText}
                  </Badge>
                </div>
              ) : (
                <p className="text-xs italic" style={{ color: THEME.muted }}>
                  Menunggu panggilan MC...
                </p>
              )}
            </div>
          </div>

          {/* Shutter Mode Panel (toggleable) */}
          {showShutterPanel && (
            <div className="px-3 py-1.5 border-t" style={{ borderColor: THEME.border }}>
              {renderShutterModeSelector(true)}
              {videoDevices.length > 1 && (
                <div className="mt-1.5">
                  <Select value={selectedDeviceId} onValueChange={setSelectedDeviceId}>
                    <SelectTrigger
                      className="text-[10px] h-7 w-full"
                      style={{ backgroundColor: THEME.bg, borderColor: THEME.border, color: THEME.muted }}
                    >
                      <Video className="size-3 mr-1 shrink-0" style={{ color: THEME.gold }} />
                      <SelectValue placeholder="Pilih Kamera" />
                    </SelectTrigger>
                    <SelectContent style={{ backgroundColor: THEME.panel, borderColor: THEME.border }}>
                      {videoDevices.map((dev) => (
                        <SelectItem key={dev.deviceId} value={dev.deviceId} style={{ color: '#ffffff' }}>
                          {dev.label}
                        </SelectItem>
                      ))}
                    </SelectContent>
                  </Select>
                </div>
              )}
            </div>
          )}

          {/* Gridline Settings Panel (toggleable) */}
          {showGridlinePanel && (
            <div className="px-3 py-1.5 border-t" style={{ borderColor: THEME.border }}>
              {renderGridlineSettings(true)}
            </div>
          )}

          {/* Queue Panel (toggleable) */}
          {showQueueOnMobile && (
            <div className="border-t" style={{ borderColor: THEME.border }}>
              {/* Operator search (photoshoot only) */}
              {renderOpSearch(true)}
              {/* Queue list */}
              <div style={{ maxHeight: '35vh' }}>
                {renderQueueList(true)}
              </div>
            </div>
          )}
        </div>
        {renderEosPicker()}
      </div>
    )
  }

  // ── DESKTOP LAYOUT ──────────────────────────────────────────────────────
  return (
    <div className="flex flex-col h-full overflow-hidden" style={{ backgroundColor: THEME.bg }}>
      {/* ── 4 stat pills: ANTREAN / PROSES / SELESAI / TOTAL (mirrors MC panel) ──
          Per-channel counts so operator + MC + admin pantau progres simultan
          with the same 4 categories. Always visible at the top of the panel. */}
      <div
        className="shrink-0 flex items-center gap-1.5 px-2 py-1.5 overflow-x-auto"
        style={{ backgroundColor: THEME.panel, borderBottom: `1px solid ${THEME.border}` }}
      >
        {/* ANTREAN (pending) */}
        <div className="flex flex-col items-center justify-center rounded-md shrink-0 px-2 py-0.5 min-w-[48px]" style={{ backgroundColor: `${THEME.border}33`, border: `1px solid ${THEME.muted}44` }}>
          <span className="font-bold leading-none text-sm" style={{ color: THEME.muted }}>{opAntreanCount}</span>
          <span className="uppercase tracking-wider font-semibold leading-tight text-[7px]" style={{ color: THEME.muted }}>Antrean</span>
        </div>
        {/* PROSES (sent + active) */}
        <div className="flex flex-col items-center justify-center rounded-md shrink-0 px-2 py-0.5 min-w-[48px]" style={{ backgroundColor: `#06b6d422`, border: `1px solid #06b6d444` }}>
          <span className="font-bold leading-none text-sm" style={{ color: '#06b6d4' }}>{opProsesCount}</span>
          <span className="uppercase tracking-wider font-semibold leading-tight text-[7px]" style={{ color: '#06b6d4' }}>Proses</span>
        </div>
        {/* SELESAI (done) */}
        <div className="flex flex-col items-center justify-center rounded-md shrink-0 px-2 py-0.5 min-w-[48px]" style={{ backgroundColor: `#22c55e22`, border: `1px solid #22c55e44` }}>
          <span className="font-bold leading-none text-sm" style={{ color: '#22c55e' }}>{opSelesaiCount}</span>
          <span className="uppercase tracking-wider font-semibold leading-tight text-[7px]" style={{ color: '#22c55e' }}>Selesai</span>
        </div>
        {/* TOTAL */}
        <div className="flex flex-col items-center justify-center rounded-md shrink-0 px-2 py-0.5 min-w-[48px]" style={{ backgroundColor: `${THEME.gold}22`, border: `1px solid ${THEME.gold}44` }}>
          <span className="font-bold leading-none text-sm" style={{ color: THEME.gold }}>{opTotalCount}</span>
          <span className="uppercase tracking-wider font-semibold leading-tight text-[7px]" style={{ color: THEME.gold }}>Total</span>
        </div>
        {typeof window !== 'undefined' && (window as any).saatirilAPI?.backToLogin && (
          <button
            onClick={() => (window as any).saatirilAPI.backToLogin()}
            className="flex items-center gap-1 rounded-md cursor-pointer transition-all hover:brightness-125 shrink-0 px-1.5 py-0.5 text-[8px]"
            style={{
              backgroundColor: `${THEME.border}33`,
              color: THEME.muted,
              border: `1px solid ${THEME.border}`,
            }}
            title="Kembali ke halaman login (ganti server / retry)"
          >
            ← Login
          </button>
        )}
      </div>
      {/* Main resizable area */}
      <ResizablePanelGroup direction="horizontal" className="flex-1 min-h-0">
        {/* LEFT: Camera zone + capture button */}
        <ResizablePanel defaultSize={65} minSize={40} maxSize={85}>
          <div className="flex flex-col h-full">
            {/* Camera zone */}
            <div
              ref={cameraZoneRef}
              className="flex-1 flex items-center justify-center min-h-0 p-2 relative"
            >
              {renderCameraView()}

            </div>

            {/* Capture Button (full width of left panel) */}
            <div
              className="shrink-0 w-full px-4 py-3 border-t"
              style={{
                backgroundColor: `${THEME.panel}ee`,
                borderColor: THEME.border,
                backdropFilter: 'blur(12px)',
              }}
            >
              <div className="mx-auto w-full max-w-xl">
                {renderCaptureButton('xl')}
              </div>
            </div>
          </div>
        </ResizablePanel>

        {/* Resizable handle */}
        <ResizableHandle
          withHandle
          className="w-1.5 hover:w-2 transition-all duration-150"
          style={{
            backgroundColor: THEME.border,
          }}
        />

        {/* RIGHT: Toolbar + Target info + toggleable panels */}
        <ResizablePanel defaultSize={35} minSize={12} maxSize={60}>
          <div className="flex flex-col h-full min-w-0" style={{ backgroundColor: THEME.panel }}>
            {/* ── Toolbar Row (top of right panel, no longer covering camera) ── */}
            <div
              className="shrink-0 flex flex-wrap items-center gap-1 px-1.5 py-1.5 border-b min-w-0"
              style={{ borderColor: THEME.border }}
            >
              {renderToolbarButton(
                <Camera className="size-3.5" />,
                'Shutter',
                showShutterPanel,
                () => setShowShutterPanel((v) => !v),
                shutterMode !== 'manual' ? (
                  <span className="text-[9px] font-bold px-1.5 py-0.5 rounded-full" style={{ backgroundColor: `${THEME.gold}33`, color: THEME.gold, border: `1px solid ${THEME.gold}55` }}>
                    {shutterMode === 'ai' ? 'AI' : getTimerDuration(shutterMode) + 's'}
                  </span>
                ) : undefined,
              )}
              {renderToolbarButton(
                <Grid3x3 className="size-3.5" />,
                'Grid',
                showGridlinePanel,
                () => setShowGridlinePanel((v) => !v),
                gridlineEnabled ? (
                  <span className="text-[9px] font-bold px-1.5 py-0.5 rounded-full" style={{ backgroundColor: `${THEME.gold}33`, color: THEME.gold, border: `1px solid ${THEME.gold}55` }}>
                    {gridlineType === 'thirds' ? '⅓' : gridlineType === 'quarters' ? '¼' : gridlineType === 'crosshair' ? '+' : '✕'}
                  </span>
                ) : undefined,
              )}
              {renderToolbarButton(
                <List className="size-3.5" />,
                'Antrean',
                showQueuePanel,
                () => setShowQueuePanel((v) => !v),
                remainingCount > 0 ? (
                  <span className="text-[9px] font-bold px-1.5 py-0.5 rounded-full" style={{
                    backgroundColor: remainingCount > 10 ? `${THEME.red}33` : `${THEME.gold}33`,
                    color: remainingCount > 10 ? THEME.red : THEME.gold,
                    border: `1px solid ${remainingCount > 10 ? `${THEME.red}55` : `${THEME.gold}55`}`,
                  }}>
                    {remainingCount}
                  </span>
                ) : undefined,
              )}
              <div className="flex-1" />
              {renderToolbarButton(
                isFullscreen ? <Minimize className="size-3.5" /> : <Maximize className="size-3.5" />,
                isFullscreen ? 'Keluar FS' : 'Fullscreen',
                isFullscreen,
                toggleFullscreen,
              )}
            </div>

            {/* Target Info Row — compact, always visible */}
            <div className="shrink-0 flex items-center gap-1.5 px-1.5 py-1.5 border-b min-w-0" style={{ borderColor: THEME.border }}>
              <div
                className="shrink-0 flex items-center justify-center w-6 h-6 rounded-full border-2"
                style={{
                  backgroundColor: THEME.bg,
                  borderColor: hasActiveTarget ? THEME.gold : THEME.border,
                }}
              >
                <User className="size-2.5" style={{ color: hasActiveTarget ? THEME.gold : THEME.border }} />
              </div>

              <div className="flex-1 min-w-0">
                {hasActiveTarget ? (
                  <div className="flex items-center gap-1 min-w-0">
                    <div className="min-w-0 flex-1">
                      <p className="text-xs font-bold leading-tight truncate" style={{ color: '#ffffff' }}>
                        {opCurrentTarget.nama}
                      </p>
                      <p className="text-[9px] font-mono truncate" style={{ color: THEME.muted }}>
                        {opCurrentTarget.nim}
                      </p>
                    </div>
                    <Badge
                      className={`text-[8px] px-1 py-0 shrink-0 ${hasActiveTarget && !sending ? 'animate-pulse' : ''}`}
                      style={{
                        backgroundColor: capturePhase === 'ready-1' ? `${THEME.gold}33` : capturePhase === 'ready-2' ? '#22c55e33' : capturePhase === 'sending' ? `${THEME.border}66` : `${THEME.border}44`,
                        color: capturePhase === 'ready-1' ? THEME.gold : capturePhase === 'ready-2' ? '#4ade80' : THEME.muted,
                        border: `1px solid ${capturePhase === 'ready-1' ? `${THEME.gold}66` : capturePhase === 'ready-2' ? '#22c55e66' : THEME.border}`,
                      }}
                    >
                      {capturePhase === 'sending' && <Loader2 className="size-2 mr-0.5 animate-spin" />}
                      {capturePhase === 'ready-1' && <Camera className="size-2 mr-0.5" />}
                      {capturePhase === 'ready-2' && <CheckCircle2 className="size-2 mr-0.5" />}
                      {capturePhase === 'standby' && <Clock className="size-2 mr-0.5" />}
                      {progressText}
                    </Badge>
                  </div>
                ) : (
                  <p className="text-[10px] italic truncate" style={{ color: THEME.muted }}>
                    Menunggu panggilan MC...
                  </p>
                )}
              </div>
            </div>

            {/* Camera selector dropdown */}
            <div className="shrink-0 px-1.5 py-1 border-b min-w-0" style={{ borderColor: THEME.border }}>
              <Select value={selectedDeviceId} onValueChange={setSelectedDeviceId}>
                <SelectTrigger className="w-full text-[10px] h-6 min-w-0" style={{ backgroundColor: THEME.bg, borderColor: THEME.border, color: THEME.muted }}>
                  <Video className="size-2.5 mr-1 shrink-0" style={{ color: THEME.gold }} />
                  <SelectValue placeholder="Pilih Kamera" />
                </SelectTrigger>
                <SelectContent style={{ backgroundColor: THEME.panel, borderColor: THEME.border }}>
                  {videoDevices.length === 0 ? (
                    <SelectItem value="__none" disabled>Tidak ada kamera</SelectItem>
                  ) : (
                    videoDevices.map((dev) => (
                      <SelectItem key={dev.deviceId} value={dev.deviceId} style={{ color: '#ffffff' }}>{dev.label}</SelectItem>
                    ))
                  )}
                </SelectContent>
              </Select>
            </div>

            {/* Fixed panels at top — NOT inside scrollable area */}
            {showShutterPanel && (
              <div className="shrink-0 px-1.5 py-1.5 border-b min-w-0" style={{ borderColor: THEME.border }}>
                <Card className="border rounded-lg overflow-hidden min-w-0" style={{ backgroundColor: THEME.card, borderColor: THEME.gold }}>
                  <CardContent className="p-1.5 min-w-0">
                    {renderShutterModeSelector(true)}
                  </CardContent>
                </Card>
              </div>
            )}
            {showGridlinePanel && (
              <div className="shrink-0 px-1.5 py-1.5 border-b min-w-0" style={{ borderColor: THEME.border }}>
                <Card className="border rounded-lg overflow-hidden min-w-0" style={{ backgroundColor: THEME.card, borderColor: THEME.gold }}>
                  <CardContent className="p-1.5 min-w-0">
                    {renderGridlineSettings(true)}
                  </CardContent>
                </Card>
              </div>
            )}
            {/* MC Call Panel (Antre dari MC) — FIXED, own internal scroll */}
            {showQueuePanel && (
              <div className="shrink-0 px-1.5 py-1.5 border-b min-w-0" style={{ borderColor: THEME.border }}>
                {renderOpSearch(true)}
              </div>
            )}
            {/* Queue Panel (Antrean) — own SEPARATE scroll area */}
            {showQueuePanel && (
              <ScrollArea className="flex-1 min-h-0">
                <div className="px-1.5 py-1.5 min-w-0">
                  {renderQueueList(true)}
                </div>
              </ScrollArea>
            )}
          </div>
        </ResizablePanel>
      </ResizablePanelGroup>
          {renderMonitorLock()}
      {renderLockToggle()}
      {/* EOS live view: window picker (portal on <body>) */}
      {renderEosPicker()}
</div>
      
  )
      {renderMonitorLock()}
      {renderLockToggle()}
}

export default OperatorPanel
