import React, { useCallback, useEffect, useRef, useState } from "react";
import {
  apiUrl,
  cancelDownloadJob,
  createDownloadJob,
  createLickLink,
  getClientId,
  probeMediaUrl,
  releaseJobTempFile,
  resolveLickLink,
} from "./api";
import {
  DEFAULT_CONNECTIONS,
  multiThreadDownload,
  triggerDirectSave,
  type TransferProgress,
} from "./chunk-downloader";
import type { MediaJob, ProbeInfo, ProbedQualityOption } from "./types";
import { SEO_PAGES, SHARED_FAQS, findSeoPage, type SeoPage } from "./seo-pages";

/* One form for every link: the download page then lists every quality the
   source offers (video, audio and thumbnail), so no category picker is needed. */

/* ── Landing page content ─────────────────────────────────────────────── */
const STEPS = [
  { n: "01", title: "Paste a link", copy: "From YouTube, TikTok, Instagram, X or any of 1,000+ sites." },
  { n: "02", title: "Pick a quality", copy: "See every resolution the source really has, with its exact file size." },
  { n: "03", title: "Save it", copy: "The file downloads straight to your device, and resumes by itself if your connection drops." },
];

const FORMATS = [
  { tag: "WEBM", title: "4K & 2K video", spec: "2160p · 1440p", copy: "Native VP9 + Opus, served as-is with no re-encoding." },
  { tag: "MP4", title: "Full HD video", spec: "1080p and below", copy: "H.264 + AAC with faststart, so it plays on iPhone, Mac and Windows." },
  { tag: "MP3", title: "Audio only", spec: "320 kbps", copy: "High-bitrate MP3 with title tags and cover art built in." },
  { tag: "JPG", title: "Thumbnail", spec: "Full resolution", copy: "The original cover image, ready for a playlist or a post." },
];

const PLATFORMS = [
  "YouTube",
  "YouTube Shorts",
  "TikTok",
  "Instagram Reels",
  "X / Twitter",
  "Facebook",
  "Vimeo",
  "Reddit",
  "SoundCloud",
  "Twitch clips",
  "Dailymotion",
];


function isValidHttpUrl(value: string): boolean {
  try {
    const u = new URL(value.trim());
    return u.protocol === "http:" || u.protocol === "https:";
  } catch {
    return false;
  }
}

function isCompleteMediaUrl(value: string): boolean {
  try {
    const u = new URL(value.trim());
    if (u.protocol !== "http:" && u.protocol !== "https:") return false;
    if (!u.hostname.includes(".")) return false;
    return u.pathname.length > 1 || u.search.length > 1;
  } catch {
    return false;
  }
}

function formatDuration(sec: number | null): string {
  if (sec == null || !Number.isFinite(sec)) return "";
  const s = Math.max(0, Math.round(sec));
  const h = Math.floor(s / 3600);
  const m = Math.floor((s % 3600) / 60);
  const r = s % 60;
  return h
    ? `${h}:${String(m).padStart(2, "0")}:${String(r).padStart(2, "0")}`
    : `${m}:${String(r).padStart(2, "0")}`;
}

/* What the loading overlay says as the wait grows, so a slow site never looks stuck. */
function probeMessage(seconds: number): string {
  if (seconds < 4) return "Inspecting your link…";
  if (seconds < 10) return "Reading the available qualities…";
  if (seconds < 20) return "Measuring exact file sizes…";
  if (seconds < 40) return "Some sites take a little longer…";
  return "Still working, hang tight…";
}

function formatBytes(bytes: number | null): string {
  if (!bytes || bytes <= 0) return "";
  if (bytes < 1024 * 1024) return `${Math.max(1, Math.round(bytes / 1024))} KB`;
  if (bytes < 1024 * 1024 * 1024) return `${(bytes / (1024 * 1024)).toFixed(1)} MB`;
  return `${(bytes / (1024 * 1024 * 1024)).toFixed(2)} GB`;
}

function formatSpeed(bytesPerSec: number | null): string {
  if (!bytesPerSec || bytesPerSec <= 0) return "";
  if (bytesPerSec < 1024 * 1024) return `${Math.round(bytesPerSec / 1024)} KB/s`;
  return `${(bytesPerSec / (1024 * 1024)).toFixed(1)} MB/s`;
}

/* ── Bespoke Brand Geometric Mark & Woodblock Stamp Illustrations ───────── */
function BrandMark({ size = 22 }: { size?: number }) {
  // blue lips mark; the artwork is 740 x 520
  return (
    <img
      className="brand-mark"
      src="/logo-mark.svg"
      width={Math.round((size * 740) / 520)}
      height={size}
      alt=""
      aria-hidden="true"
      draggable={false}
    />
  );
}

/** 01 Quality-first inspection: a lens over a film strip finds every quality up to 4K. */
function StampArtCoast() {
  const ink = "#18211b";
  return (
    <svg viewBox="0 0 320 164" preserveAspectRatio="xMidYMid slice" aria-hidden="true">
      <rect width="320" height="164" fill="#d9e5df" />
      {/* film strip */}
      <rect x="-4" y="38" width="328" height="66" fill="#26302a" stroke={ink} strokeWidth="1.5" />
      {Array.from({ length: 14 }, (_, i) => (
        <g key={i}>
          <rect x={6 + i * 23} y="42" width="11" height="7" rx="1.5" fill="#d9e5df" />
          <rect x={6 + i * 23} y="93" width="11" height="7" rx="1.5" fill="#d9e5df" />
        </g>
      ))}
      {/* frames */}
      {[8, 72, 136].map((x, i) => (
        <g key={x}>
          <rect x={x} y="53" width="58" height="36" fill={["#8fb8b2", "#a8c4a0", "#8fb8b2"][i]} />
          <path d={`M${x} 89 L${x + 18} 70 L${x + 30} 80 L${x + 42} 66 L${x + 58} 89 Z`} fill={["#4f8389", "#6b9459", "#527846"][i]} />
          <circle cx={x + 46} cy="61" r="4" fill="#f5f3ec" opacity="0.85" />
        </g>
      ))}
      {/* quality ladder */}
      {[
        ["480p", 10],
        ["720p", 15],
        ["1080p", 20],
        ["4K", 26],
      ].map(([label, h], i) => (
        <g key={label}>
          <rect x={26 + i * 40} y={156 - Number(h)} width="30" height={h} rx="3" fill={i === 3 ? "#4a63f0" : "#4f8389"} stroke={ink} strokeWidth="1.3" />
          <text x={41 + i * 40} y={152 - Number(h)} textAnchor="middle" fontFamily="IBM Plex Mono, monospace" fontSize="8" fontWeight="600" fill={ink}>
            {label}
          </text>
        </g>
      ))}
      {/* lens */}
      <line x1="262" y1="104" x2="294" y2="140" stroke="#4f3728" strokeWidth="11" strokeLinecap="round" />
      <line x1="262" y1="104" x2="294" y2="140" stroke={ink} strokeWidth="1.5" strokeLinecap="round" opacity="0.5" />
      <circle cx="236" cy="76" r="40" fill="#f5f3ec" fillOpacity="0.9" stroke={ink} strokeWidth="3" />
      <circle cx="236" cy="76" r="34" fill="none" stroke="#8fb8b2" strokeWidth="2" />
      <text x="236" y="84" textAnchor="middle" fontFamily="Pixelify Sans, monospace" fontSize="26" fontWeight="700" fill="#2438c8">
        4K
      </text>
      <text x="236" y="98" textAnchor="middle" fontFamily="IBM Plex Mono, monospace" fontSize="7.5" fill={ink}>
        2160p · 412 MB
      </text>
      <path d="M212 54 Q220 46 232 44" stroke="#ffffff" strokeWidth="3" fill="none" strokeLinecap="round" opacity="0.9" />
    </svg>
  );
}

/** 02 Single-pass extraction: video and audio streams merge into one MP4. */
function StampArtSky() {
  const ink = "#1b2638";
  const pipe = (d: string) => (
    <>
      <path d={d} stroke={ink} strokeWidth="11" fill="none" strokeLinecap="round" />
      <path d={d} stroke="#ede8d8" strokeWidth="8" fill="none" strokeLinecap="round" />
      <path d={d} stroke="#4a63f0" strokeWidth="2" fill="none" strokeLinecap="round" strokeDasharray="3 7" />
    </>
  );
  return (
    <svg viewBox="0 0 320 164" preserveAspectRatio="xMidYMid slice" aria-hidden="true">
      <rect width="320" height="164" fill="#3a6ea5" />
      <path d="M0 132 C60 116 110 146 176 130 C228 118 268 140 320 126 L320 164 L0 164 Z" fill="#2f5d8f" />
      {/* streams into the merge point */}
      {pipe("M108 46 C150 46 156 82 196 82")}
      {pipe("M108 116 C150 116 156 82 196 82")}
      {pipe("M196 82 L226 82")}
      {/* video card */}
      <rect x="18" y="22" width="90" height="50" rx="5" fill="#ede8d8" stroke={ink} strokeWidth="1.5" />
      <rect x="25" y="29" width="76" height="36" rx="2" fill="#8fb1d6" />
      <path d="M25 65 L50 46 L66 56 L82 42 L101 65 Z" fill="#5d86b8" />
      <circle cx="63" cy="47" r="10" fill="#ede8d8" stroke={ink} strokeWidth="1.3" />
      <path d="M60 42 L68 47 L60 52 Z" fill={ink} />
      {/* audio card */}
      <rect x="18" y="96" width="90" height="40" rx="5" fill="#ede8d8" stroke={ink} strokeWidth="1.5" />
      {[6, 14, 22, 12, 26, 18, 9, 20, 13, 24, 8, 16].map((h, i) => (
        <rect key={i} x={26 + i * 6.4} y={116 - h / 2} width="3.4" height={h} rx="1.7" fill={i % 3 === 1 ? "#4a63f0" : "#5d86b8"} />
      ))}
      {/* merged MP4 file */}
      <path d="M226 26 H278 L300 48 V138 H226 Z" fill="#ede8d8" stroke={ink} strokeWidth="1.8" strokeLinejoin="round" />
      <path d="M278 26 V48 H300" fill="#d6cfb9" stroke={ink} strokeWidth="1.8" strokeLinejoin="round" />
      <rect x="226" y="92" width="74" height="24" fill="#2438c8" stroke={ink} strokeWidth="1.5" />
      <text x="263" y="109" textAnchor="middle" fontFamily="Pixelify Sans, monospace" fontSize="15" fontWeight="700" fill="#ffffff">
        MP4
      </text>
      <path d="M244 58 L256 68 L244 78 Z" fill={ink} opacity="0.75" />
      <path d="M262 62 Q270 68 262 74 M268 58 Q280 68 268 78" stroke={ink} strokeWidth="2" fill="none" strokeLinecap="round" opacity="0.75" />
      <text x="263" y="130" textAnchor="middle" fontFamily="IBM Plex Mono, monospace" fontSize="7.5" fill={ink}>
        H.264 + AAC
      </text>
    </svg>
  );
}

/** 03 Resumable direct save: parallel chunks fill in (one resumes) and land on the device. */
function StampArtTerraces() {
  const ink = "#1c2419";
  const lanes = [
    { y: 26, fill: 0.92 },
    { y: 56, fill: 0.7, retry: true },
    { y: 86, fill: 1 },
    { y: 116, fill: 0.84 },
  ];
  const start = 18;
  const width = 168;
  return (
    <svg viewBox="0 0 320 164" preserveAspectRatio="xMidYMid slice" aria-hidden="true">
      <rect width="320" height="164" fill="#c7d3b4" />
      <path d="M0 150 Q92 134 184 152 T320 142 L320 164 L0 164 Z" fill="#9fb27d" stroke={ink} strokeWidth="1.2" />
      {lanes.map((lane, i) => (
        <g key={lane.y}>
          <rect x={start} y={lane.y} width={width} height="20" rx="10" fill="#e3e8d6" stroke={ink} strokeWidth="1.4" />
          <rect x={start + 3} y={lane.y + 3} width={(width - 6) * lane.fill} height="14" rx="7" fill={["#637b45", "#b7b46a", "#82995d", "#637b45"][i]} />
          {Array.from({ length: Math.floor(lane.fill * 9) }, (_, k) => (
            <line key={k} x1={start + 20 + k * 18} y1={lane.y + 4} x2={start + 20 + k * 18} y2={lane.y + 16} stroke={ink} strokeWidth="1" opacity="0.25" />
          ))}
          {lane.retry && (
            <g transform={`translate(${start + 3 + (width - 6) * lane.fill + 12} ${lane.y + 10})`}>
              <circle r="9" fill="#f5f3ec" stroke={ink} strokeWidth="1.4" />
              <path d="M4.5 -2.5 A5 5 0 1 0 5 2" stroke="#2438c8" strokeWidth="1.8" fill="none" strokeLinecap="round" />
              <path d="M2 -5.5 L5.5 -2.2 L1.4 -0.6" stroke="#2438c8" strokeWidth="1.8" fill="none" strokeLinecap="round" strokeLinejoin="round" />
            </g>
          )}
          <path d={`M${start + width + 4} ${lane.y + 10} C 210 ${lane.y + 10}, 212 82, 226 82`} stroke={ink} strokeWidth="1.3" fill="none" strokeDasharray="3 4" opacity="0.55" />
        </g>
      ))}
      {/* phone */}
      <rect x="226" y="18" width="70" height="128" rx="12" fill="#3a2b22" stroke={ink} strokeWidth="1.6" />
      <rect x="233" y="28" width="56" height="106" rx="6" fill="#f5f3ec" />
      <rect x="252" y="22" width="18" height="3" rx="1.5" fill="#6d4c37" />
      <circle cx="261" cy="70" r="19" fill="#2438c8" stroke={ink} strokeWidth="1.5" />
      <path d="M261 59 V78 M253 71 L261 79 L269 71" stroke="#ffffff" strokeWidth="3" fill="none" strokeLinecap="round" strokeLinejoin="round" />
      <rect x="240" y="100" width="42" height="6" rx="3" fill="#d6dcc6" />
      <rect x="240" y="100" width="42" height="6" rx="3" fill="#637b45" />
      <text x="261" y="122" textAnchor="middle" fontFamily="IBM Plex Mono, monospace" fontSize="8" fontWeight="600" fill={ink}>
        saved ✓
      </text>
    </svg>
  );
}

function IconGitHub() {
  return (
    <svg width="16" height="16" viewBox="0 0 24 24" fill="currentColor" aria-hidden="true">
      <path d="M12 .5C5.65.5.5 5.65.5 12a11.5 11.5 0 0 0 7.86 10.92c.58.1.79-.25.79-.56v-2c-3.2.7-3.87-1.37-3.87-1.37-.53-1.33-1.28-1.69-1.28-1.69-1.05-.72.08-.7.08-.7 1.16.08 1.77 1.19 1.77 1.19 1.03 1.77 2.7 1.26 3.36.96.1-.75.4-1.26.73-1.55-2.56-.29-5.25-1.28-5.25-5.69 0-1.26.45-2.29 1.19-3.1-.12-.29-.52-1.46.11-3.05 0 0 .97-.31 3.17 1.18a11 11 0 0 1 5.77 0c2.2-1.49 3.17-1.18 3.17-1.18.63 1.59.23 2.76.11 3.05.74.81 1.19 1.84 1.19 3.1 0 4.42-2.7 5.4-5.27 5.68.41.36.78 1.06.78 2.14v3.17c0 .31.21.67.8.56A11.5 11.5 0 0 0 23.5 12C23.5 5.65 18.35.5 12 .5Z" />
    </svg>
  );
}

/* ── /lick/{id} Page Component ─────────────────────────────────────────────
   The address bar only shows a random id that expires after 10 minutes; the
   media URL is looked up from the server (or carried in history state). */
interface DownloadRouteParams {
  lickId: string;
  url?: string;
}

const LICK_PATH = /^\/lick\/([A-Za-z0-9_-]{10})\/?$/;

const IS_BROWSER = typeof window !== "undefined";

function parseRouteFromLocation(): DownloadRouteParams | null {
  if (!IS_BROWSER) return null;
  const m = window.location.pathname.match(LICK_PATH);
  if (!m) return null;
  const state = window.history.state as { lickUrl?: unknown } | null;
  const url = typeof state?.lickUrl === "string" && isValidHttpUrl(state.lickUrl) ? state.lickUrl : undefined;
  return { lickId: m[1], url };
}

/** True for URLs this app can show; anything else gets the "not found" page. */
function isKnownPath(path: string): boolean {
  return Boolean(findSeoPage(path)) || LICK_PATH.test(path) || path === "/download";
}

/** Old /download?url=... links: the media URL to move onto a /lick/{id} link. */
function legacyDownloadUrl(): string | null {
  if (!IS_BROWSER) return null;
  if (window.location.pathname !== "/download") return null;
  const url = new URLSearchParams(window.location.search).get("url") || "";
  return isValidHttpUrl(url) ? url : null;
}

function DownloadPage({
  params,
  onBack,
}: {
  params: DownloadRouteParams;
  onBack: () => void;
}) {
  const [mediaUrl, setMediaUrl] = useState<string | null>(params.url ?? null);
  const [probeInfo, setProbeInfo] = useState<ProbeInfo | null>(null);
  const [probing, setProbing] = useState(true);
  const [probeError, setProbeError] = useState<string | null>(null);
  const [probeSeconds, setProbeSeconds] = useState(0);

  useEffect(() => {
    if (!probing) return;
    setProbeSeconds(0);
    const started = Date.now();
    const t = window.setInterval(() => {
      setProbeSeconds(Math.floor((Date.now() - started) / 1000));
    }, 1000);
    return () => clearInterval(t);
  }, [probing]);

  const [selectedQualityId, setSelectedQualityId] = useState<string | null>(null);
  const [job, setJob] = useState<MediaJob | null>(null);
  const [transfer, setTransfer] = useState<TransferProgress | null>(null);
  const [downloadError, setDownloadError] = useState<string | null>(null);
  const [savedNotice, setSavedNotice] = useState(false);

  const transferAbortRef = useRef<AbortController | null>(null);
  const streamCleanupRef = useRef<(() => void) | null>(null);
  const startedTransferJobIdRef = useRef<string | null>(null);
  const cachedBlobRef = useRef<{ jobId: string; url: string; filename: string } | null>(null);

  const clearCachedBlob = useCallback(() => {
    if (cachedBlobRef.current) {
      URL.revokeObjectURL(cachedBlobRef.current.url);
      cachedBlobRef.current = null;
    }
  }, []);

  const startMultiThreadSave = useCallback(
    (completedJob: MediaJob) => {
      if (!completedJob.downloadUrl) return;
      if (startedTransferJobIdRef.current === completedJob.id) return;
      startedTransferJobIdRef.current = completedJob.id;

      transferAbortRef.current?.abort();
      const ac = new AbortController();
      transferAbortRef.current = ac;

      const fullFileUrl = apiUrl(completedJob.downloadUrl);
      const filename = completedJob.filename || "media-licker.mp4";

      multiThreadDownload({
        url: fullFileUrl,
        filename,
        mimeType: completedJob.mimeType || "application/octet-stream",
        knownSize: completedJob.fileSize,
        threads: DEFAULT_CONNECTIONS,
        signal: ac.signal,
        onProgress: (prog) => {
          setTransfer(prog);
          if (prog.phase === "done") {
            setSavedNotice(true);
          }
        },
      })
        .then((res) => {
          if (res.blobUrl) {
            clearCachedBlob();
            cachedBlobRef.current = {
              jobId: completedJob.id,
              url: res.blobUrl,
              filename,
            };
            releaseJobTempFile(completedJob.id).catch(() => {});
          }
        })
        .catch((err) => {
          if ((err as Error).name === "AbortError") return;
          triggerDirectSave(fullFileUrl, filename);
          setSavedNotice(true);
        });
    },
    [clearCachedBlob],
  );

  // Probe available qualities & file sizes without auto-downloading
  const loadProbe = useCallback(() => {
    const probeAc = new AbortController();
    setProbing(true);
    setProbeError(null);
    setProbeInfo(null);

    (async () => {
      const url = mediaUrl ?? (await resolveLickLink(params.lickId, probeAc.signal));
      setMediaUrl(url);
      return probeMediaUrl(url, probeAc.signal);
    })()
      .then((info) => {
        setProbeInfo(info);
        setProbing(false);
      })
      .catch((err) => {
        if ((err as Error).name !== "AbortError") {
          setProbeError((err as Error).message || "Could not inspect link.");
          setProbing(false);
        }
      });

    return () => probeAc.abort();
    // mediaUrl is read once per load; resolving it must not re-trigger the probe
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [params.lickId]);

  useEffect(() => {
    const cancelProbe = loadProbe();
    return () => {
      cancelProbe();
      streamCleanupRef.current?.();
      transferAbortRef.current?.abort();
      clearCachedBlob();
    };
  }, [loadProbe, clearCachedBlob]);

  const startQualityDownload = useCallback(
    async (opt: ProbedQualityOption) => {
      streamCleanupRef.current?.();
      transferAbortRef.current?.abort();
      clearCachedBlob();

      setSelectedQualityId(opt.id);
      setJob(null);
      setTransfer(null);
      setDownloadError(null);
      setSavedNotice(false);
      startedTransferJobIdRef.current = null;

      let active = true;
      let es: EventSource | null = null;
      let pollTimer: number | null = null;

      streamCleanupRef.current = () => {
        active = false;
        es?.close();
        if (pollTimer) clearInterval(pollTimer);
      };

      try {
        if (!mediaUrl) throw new Error("This link has expired. Paste it again to get a new one.");
        const created = await createDownloadJob({
          url: mediaUrl,
          downloadType: opt.downloadType,
          codec: "auto",
          format: opt.format,
          quality: opt.quality,
          audioTags: "with_cover",
          formatId: opt.formatId,
          info: probeInfo,
        });
        if (!active) return;
        setJob(created);

        const clientId = encodeURIComponent(getClientId());
        es = new EventSource(apiUrl(`/api/events?ownerId=${clientId}`));

        const handleJobUpdate = (incoming: MediaJob) => {
          if (incoming.id !== created.id || !active) return;
          setJob(incoming);
          if (incoming.status === "completed") {
            startMultiThreadSave(incoming);
          } else if (incoming.status === "error" || incoming.status === "canceled") {
            setDownloadError(incoming.error || "Download failed.");
          }
        };

        for (const evtName of ["added", "updated", "completed", "failed", "canceled"]) {
          es.addEventListener(evtName, (ev) => {
            const payload = JSON.parse((ev as MessageEvent).data) as { job?: MediaJob };
            if (payload.job) handleJobUpdate(payload.job);
          });
        }

        pollTimer = window.setInterval(async () => {
          try {
            const res = await fetch(apiUrl(`/api/jobs/${encodeURIComponent(created.id)}`));
            const data = (await res.json()) as { ok?: boolean; job?: MediaJob };
            if (data.ok && data.job) {
              handleJobUpdate(data.job);
              if (["completed", "error", "canceled"].includes(data.job.status) && pollTimer) {
                clearInterval(pollTimer);
              }
            }
          } catch {
            // ignore transient network blip
          }
        }, 1200);
      } catch (err) {
        if (active) setDownloadError((err as Error).message);
      }
    },
    [mediaUrl, probeInfo, startMultiThreadSave, clearCachedBlob],
  );

  const title = probeInfo?.title || job?.title || mediaUrl || "Your link";
  const thumb = probeInfo?.thumbnail || job?.thumbnail;
  const duration = probeInfo?.duration ?? job?.duration ?? null;
  const extractor = probeInfo?.extractor || job?.extractor;

  const isDownloading = Boolean(selectedQualityId && (job || !downloadError));
  let stageLabel = "Preparing your file…";
  let overallPercent = 8;

  if (downloadError) {
    stageLabel = "Download stopped";
    overallPercent = 0;
  } else if (savedNotice || transfer?.phase === "done") {
    stageLabel = "Downloaded automatically to your device";
    overallPercent = 100;
  } else if (transfer) {
    stageLabel =
      transfer.phase === "saving"
        ? "Saving to your device…"
        : transfer.retries > 0
          ? `Saving to your device… (recovered ${transfer.retries} dropped ${transfer.retries === 1 ? "piece" : "pieces"})`
          : "Saving to your device…";
    overallPercent = 70 + Math.round(transfer.percent * 0.3);
  } else if (job?.status === "postprocessing") {
    stageLabel = "Muxing stream inside yt-dlp…";
    overallPercent = 68;
  } else if (job?.status === "downloading") {
    const p = job.percent ?? 0;
    stageLabel = `Downloading via yt-dlp (${Math.round(p)}%)…`;
    overallPercent = Math.max(10, Math.round(p * 0.65));
  } else if (job?.status === "completed") {
    stageLabel = "Starting the transfer…";
    overallPercent = 70;
  }

  const qualityRows: ProbedQualityOption[] = probeInfo?.qualities
    ? [
        ...probeInfo.qualities,
        ...(probeInfo.thumbnail
          ? [
              {
                id: "thumbnail",
                label: "Thumbnail",
                tag: "JPG",
                fps: null,
                size: "Image",
                sizeBytes: null,
                downloadType: "thumbnail",
                format: "jpg",
                quality: "best",
              },
            ]
          : []),
      ]
    : [];

  return (
    <div className="dl-page">
      <div className="back-row">
        <button type="button" className="back-btn" onClick={onBack}>
          ← New link
        </button>
      </div>

      <div className={`dl-card ${probing ? "is-probing" : ""}`}>
        {probing && (
          <div className="probe-overlay">
            <div className="probe-panel" role="status" aria-live="polite">
              <span className="probe-spinner" aria-hidden="true" />
              <div className="probe-text">
                <span className="probe-msg">{probeMessage(probeSeconds)}</span>
                <span className="probe-time mono">{probeSeconds}s</span>
              </div>
              <span className="probe-bar" aria-hidden="true">
                <span />
              </span>
            </div>
          </div>
        )}
        <div className="dl-media-row">
          <div className="dl-thumb-box">
            {thumb ? (
              <img src={thumb} alt={title} />
            ) : probing ? (
              <span className="skel skel-fill" aria-hidden="true" />
            ) : (
              <span>No thumbnail</span>
            )}
          </div>
          {probing && !probeInfo ? (
            <div className="skel-head" aria-hidden="true">
              <span className="skel skel-line" style={{ width: "92%" }} />
              <span className="skel skel-line" style={{ width: "64%" }} />
              <div className="skel-pills">
                <span className="skel skel-pill" style={{ width: 64 }} />
                <span className="skel skel-pill" style={{ width: 48 }} />
                <span className="skel skel-pill" style={{ width: 88 }} />
              </div>
            </div>
          ) : (
            <div>
              <h2 className="dl-title">{title}</h2>
              <div className="dl-meta mono">
                {extractor && <span className="meta-pill">{extractor}</span>}
                {duration != null && <span className="meta-pill">{formatDuration(duration)}</span>}
                {probeInfo?.maxHeight && (
                  <span className="meta-pill">
                    Max {probeInfo.maxHeight >= 2160 ? "4K (2160p)" : `${probeInfo.maxHeight}p`}
                  </span>
                )}
              </div>
            </div>
          )}
        </div>

        {probing && (
          <>
            <div className="quality-list" aria-hidden="true">
              {[0, 1, 2, 3].map((i) => (
                <div className="quality-row skel-row" key={i}>
                  <div className="quality-row-top">
                    <div className="quality-row-info">
                      <span className="skel skel-label" style={{ width: [96, 84, 104, 72][i] }} />
                      <span className="skel skel-tag" />
                      <span className="skel skel-tag" style={{ width: 40 }} />
                    </div>
                    <div className="quality-row-right">
                      <span className="skel skel-size" />
                      <span className="skel skel-btn" />
                    </div>
                  </div>
                </div>
              ))}
            </div>
          </>
        )}

        {probeError && (
          <div className="error-banner" style={{ marginBottom: "18px" }}>
            {probeError}{" "}
            {!/expired/i.test(probeError) && (
              <button
                type="button"
                className="back-btn"
                style={{ marginLeft: "10px", padding: "3px 10px" }}
                onClick={loadProbe}
              >
                Retry
              </button>
            )}
          </div>
        )}

        {!probing && qualityRows.length > 0 && (
          <div className="quality-list" aria-label="Available qualities">
            {qualityRows.map((opt) => {
              const isActive = selectedQualityId === opt.id;
              const isBusy =
                isActive &&
                !downloadError &&
                job?.status !== "completed" &&
                job?.status !== "error" &&
                job?.status !== "canceled";
              const isDone = isActive && job?.status === "completed" && Boolean(job.downloadUrl);
              const displaySize = isDone && job?.fileSizeLabel ? job.fileSizeLabel : opt.size;

              return (
                <div className={`quality-row ${isActive ? "active" : ""}`} key={opt.id}>
                  <div className="quality-row-top">
                    <div className="quality-row-info">
                      <span className="quality-row-label">{opt.label}</span>
                      <span
                        className={`quality-tag mono ${opt.id === "2160" ? "quality-tag-4k" : ""}`}
                      >
                        {opt.tag}
                        {opt.fps ? ` ${opt.fps}fps` : ""}
                      </span>
                      <span className="quality-tag mono">{opt.format.toUpperCase()}</span>
                    </div>

                    <div className="quality-row-right">
                      <span className="quality-size mono">{displaySize}</span>
                      {isDone && job?.downloadUrl ? (
                        <button
                          type="button"
                          className="btn-row-dl"
                          onClick={() => {
                            const cached = cachedBlobRef.current;
                            if (cached && cached.jobId === job.id) {
                              triggerDirectSave(cached.url, cached.filename);
                            } else if (job.downloadUrl) {
                              triggerDirectSave(
                                apiUrl(job.downloadUrl),
                                job.filename || "media-licker.mp4",
                              );
                            }
                          }}
                        >
                          {savedNotice ? "Save Again" : "Save File"}
                        </button>
                      ) : isBusy && job ? (
                        <button
                          type="button"
                          className="btn-cancel"
                          onClick={() => {
                            transferAbortRef.current?.abort();
                            cancelDownloadJob(job.id).catch(() => {});
                          }}
                        >
                          Cancel
                        </button>
                      ) : (
                        <button
                          type="button"
                          className="btn-row-dl"
                          disabled={isBusy}
                          onClick={() => startQualityDownload(opt)}
                        >
                          {isBusy ? "Starting…" : "Download"}
                        </button>
                      )}
                    </div>
                  </div>

                  {isActive && isDownloading && (
                    <div className="quality-row-progress">
                      <div className="progress-head">
                        <span>{stageLabel}</span>
                        <span className="mono">{overallPercent}%</span>
                      </div>
                      <div className="progress-bar-track">
                        <div className="progress-bar-fill" style={{ width: `${overallPercent}%` }} />
                      </div>
                      <div className="progress-stats mono">
                        <span>
                          {transfer
                            ? `${formatBytes(transfer.loadedBytes)} / ${formatBytes(transfer.totalBytes)}`
                            : job?.totalBytes
                              ? `${formatBytes(job.downloadedBytes)} / ${formatBytes(job.totalBytes)}`
                              : "Connecting to media stream…"}
                        </span>
                        <span>
                          {transfer?.speedBytesPerSec
                            ? `${formatSpeed(transfer.speedBytesPerSec)}`
                            : job?.speedBytesPerSec
                              ? `${formatSpeed(job.speedBytesPerSec)}`
                              : ""}
                        </span>
                      </div>
                      {downloadError && (
                        <div className="error-banner" style={{ marginTop: "10px" }}>
                          {downloadError}
                        </div>
                      )}
                    </div>
                  )}
                </div>
              );
            })}
          </div>
        )}
      </div>
    </div>
  );
}

/* ── Root Application ───────────────────────────────────────────────────── */
// The newest APK. The link goes to the release page; a plain click asks GitHub for the file
// itself, so the download starts straight away and never goes stale between releases.
const APK_PAGE = "https://github.com/zidhuxdev/Media-Licker/releases/latest";
const APK_API = "https://api.github.com/repos/zidhuxdev/Media-Licker/releases/latest";

async function downloadApk(event: React.MouseEvent) {
  if (event.button !== 0 || event.metaKey || event.ctrlKey || event.shiftKey) return;
  event.preventDefault();
  try {
    const release = await (await fetch(APK_API)).json();
    const apk = release.assets.find((a: { name: string }) => a.name.endsWith(".apk"));
    window.location.assign(apk.browser_download_url);
  } catch {
    window.location.assign(APK_PAGE);
  }
}

function ApkButton({ className, label }: { className: string; label: string }) {
  return (
    <a className={className} href={APK_PAGE} onClick={(e) => void downloadApk(e)} aria-label="Download the Android APK">
      <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2.4" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
        <path d="M12 4v11m0 0-4.5-4.5M12 15l4.5-4.5M5 20h14" />
      </svg>
      <span>{label}</span>
    </a>
  );
}

export function App({ ssrPath = "/" }: { ssrPath?: string } = {}) {
  const [routeParams, setRouteParams] = useState<DownloadRouteParams | null>(() =>
    parseRouteFromLocation(),
  );
  // Which search landing page this is ("/", "/youtube-to-mp3", …)
  const [seoPage, setSeoPage] = useState<SeoPage>(
    () => findSeoPage(IS_BROWSER ? window.location.pathname : ssrPath) || SEO_PAGES[0],
  );
  const [notFound, setNotFound] = useState(() =>
    IS_BROWSER ? !isKnownPath(window.location.pathname) : ssrPath === "/404",
  );
  const [urlInput, setUrlInput] = useState("");
  const [inputError, setInputError] = useState<string | null>(null);
  const urlInputRef = useRef<HTMLInputElement | null>(null);
  const autoLaunchTimerRef = useRef<number | null>(null);

  useEffect(() => {
    const onPop = () => {
      setRouteParams(parseRouteFromLocation());
      setSeoPage(findSeoPage(window.location.pathname) || SEO_PAGES[0]);
      setNotFound(!isKnownPath(window.location.pathname));
    };
    window.addEventListener("popstate", onPop);
    return () => window.removeEventListener("popstate", onPop);
  }, []);

  useEffect(() => {
    if (!routeParams) {
      requestAnimationFrame(() => {
        urlInputRef.current?.focus();
      });
    }
  }, [routeParams]);

  useEffect(() => {
    return () => {
      if (autoLaunchTimerRef.current) clearTimeout(autoLaunchTimerRef.current);
    };
  }, []);

  const [launching, setLaunching] = useState(false);

  // Make a 10-minute /lick/{id} link, then open it. The media URL rides in history
  // state so the page needs no extra lookup; reloads and shared links resolve the id.
  const navigateToDownload = useCallback(async (url: string, { replace = false } = {}) => {
    if (autoLaunchTimerRef.current) {
      clearTimeout(autoLaunchTimerRef.current);
      autoLaunchTimerRef.current = null;
    }
    setLaunching(true);
    try {
      const { id } = await createLickLink(url);
      const state = { lickUrl: url };
      if (replace) window.history.replaceState(state, "", `/lick/${id}`);
      else window.history.pushState(state, "", `/lick/${id}`);
      setRouteParams({ lickId: id, url });
    } catch (err) {
      if (replace) window.history.replaceState({}, "", "/");
      setInputError((err as Error).message || "Could not open that link.");
    } finally {
      setLaunching(false);
    }
  }, []);

  // Old /download?url=... links move onto a /lick/{id} link
  useEffect(() => {
    const legacy = legacyDownloadUrl();
    if (legacy) void navigateToDownload(legacy, { replace: true });
  }, [navigateToDownload]);

  const navigateHome = useCallback(() => {
    if (autoLaunchTimerRef.current) {
      clearTimeout(autoLaunchTimerRef.current);
      autoLaunchTimerRef.current = null;
    }
    setUrlInput("");
    setInputError(null);
    window.history.pushState({}, "", "/");
    setRouteParams(null);
    setSeoPage(SEO_PAGES[0]);
    setNotFound(false);
  }, []);

  // keep the tab title right when moving between pages without a reload
  useEffect(() => {
    if (notFound) document.title = "Page not found | Media Licker";
    else if (routeParams) document.title = "Pick a quality | Media Licker";
    else document.title = seoPage.title;
  }, [seoPage, routeParams, notFound]);

  const launchUrl = useCallback(
    (rawUrl: string) => {
      const trimmed = rawUrl.trim();
      if (!isValidHttpUrl(trimmed)) {
        setInputError("Please enter a valid http:// or https:// media link.");
        return;
      }
      setInputError(null);
      if (launching) return;
      void navigateToDownload(trimmed);
    },
    [navigateToDownload, launching],
  );

  const handleSubmit = (e: React.FormEvent) => {
    e.preventDefault();
    launchUrl(urlInput);
  };

  // The Paste button, as in the app: read the clipboard and go straight on if it is a link.
  const pasteFromClipboard = async () => {
    try {
      const text = (await navigator.clipboard.readText()).trim();
      setUrlInput(text);
      launchUrl(text);
    } catch {
      setInputError("Your browser blocked the clipboard. Paste into the box instead.");
      urlInputRef.current?.focus();
    }
  };

  const handlePaste = (e: React.ClipboardEvent<HTMLInputElement>) => {
    const pasted = e.clipboardData.getData("text").trim();
    if (isValidHttpUrl(pasted)) {
      e.preventDefault();
      setUrlInput(pasted);
      setInputError(null);
      launchUrl(pasted);
    }
  };

  const handleInputChange = (val: string) => {
    setUrlInput(val);
    setInputError(null);
    if (autoLaunchTimerRef.current) clearTimeout(autoLaunchTimerRef.current);
    if (isCompleteMediaUrl(val)) {
      autoLaunchTimerRef.current = window.setTimeout(() => {
        launchUrl(val);
      }, 420);
    }
  };

  return (
    <div className="page-shell">
      <header className="header">
        <div className="header-inner">
          <a
            className="logo"
            href="/"
            onClick={(e) => {
              e.preventDefault();
              navigateHome();
            }}
          >
            <span className="logo-mark">
              <BrandMark size={26} />
            </span>
            <span className="logo-word">Media <span className="logo-accent">Licker</span></span>
          </a>

          <div className="nav-links">
            <ApkButton className="footer-btn" label="APK" />
            <a
              className="footer-btn header-github"
              aria-label="GitHub"
              href="https://github.com/zidhuxdev/Media-Licker"
              target="_blank"
              rel="noreferrer"
            >
              <IconGitHub />
              <span>GitHub</span>
            </a>
          </div>
        </div>
      </header>

      <main className="main-container">
        {routeParams ? (
          <DownloadPage params={routeParams} onBack={navigateHome} />
        ) : notFound ? (
          <section className="hero-sheet not-found">
            <p className="stamps-meta mono">404</p>
            <h1 className="hero-title">Page not found</h1>
            <p className="hero-subline">
              This page does not exist. If you followed a download link, it may have expired: paste the
              video link again to get a new one.
            </p>
            <a
              className="download-cta not-found-cta"
              href="/"
              onClick={(e) => {
                e.preventDefault();
                navigateHome();
              }}
            >
              Go to the downloader
            </a>
            <ul className="sites not-found-links">
              {SEO_PAGES.filter((p) => p.path !== "/").map((p) => (
                <li key={p.path}>
                  <a className="site-chip site-link" href={p.path}>
                    {p.linkLabel}
                  </a>
                </li>
              ))}
            </ul>
          </section>
        ) : (
          <>
            <section className="hero-sheet">
              <h1 className="hero-title">{seoPage.h1}</h1>

              <p className="hero-subline">{seoPage.subline}</p>

              <form onSubmit={handleSubmit}>
                <div className="search-box">
                  <div className="search-input-wrap">
                    <input
                      ref={urlInputRef}
                      type="url"
                      className="search-input"
                      placeholder="Paste any video link"
                      value={urlInput}
                      onChange={(e) => handleInputChange(e.target.value)}
                      onPaste={handlePaste}
                      autoFocus
                      autoComplete="off"
                      spellCheck={false}
                    />
                    {urlInput ? (
                      <button
                        type="button"
                        className="clear-input mono"
                        aria-label="Clear link"
                        onClick={() => {
                          if (autoLaunchTimerRef.current) clearTimeout(autoLaunchTimerRef.current);
                          setUrlInput("");
                          urlInputRef.current?.focus();
                        }}
                      >
                        ✕
                      </button>
                    ) : (
                      <button type="button" className="paste-chip" onClick={() => void pasteFromClipboard()}>
                        Paste
                      </button>
                    )}
                  </div>
                  <button type="submit" className="download-cta" disabled={launching} aria-busy={launching}>
                    {launching ? "licking…" : <>let&apos;s lick</>}
                  </button>
                </div>
              </form>

              {inputError && <div className="error-banner">{inputError}</div>}

              <ApkButton className="footer-btn apk-cta" label="Download Android APK" />
              <p className="apk-note">Free, no login. Android 10 or newer.</p>
            </section>

            <section id="how" className="stamps-section" aria-label="How Media Licker works">
              <div className="stamps-header">
                <h2 className="stamps-heading">How it saves</h2>
                <span className="stamps-meta mono">1,000+ supported sites</span>
              </div>

              <div className="stamps-grid">
                <article className="stamp-card">
                  <div className="stamp-card-body">
                    <div className="stamp-top-bar">
                      <BrandMark />
                      <span className="stamp-num">01</span>
                    </div>
                    <div>
                      <h3 className="stamp-title">Quality-first inspection.</h3>
                      <p className="stamp-copy">
                        Loads only resolutions the source actually provides up to 4K with true byte sizes.
                      </p>
                    </div>
                  </div>
                  <div className="stamp-art">
                    <StampArtCoast />
                  </div>
                </article>

                <article className="stamp-card stamp-card-flipped">
                  <div className="stamp-art">
                    <StampArtSky />
                  </div>
                  <div className="stamp-card-body">
                    <div>
                      <h3 className="stamp-title">Single-pass extraction.</h3>
                      <p className="stamp-copy">
                        Strict H.264 + AAC faststart MP4s and native 2K/4K WEBM assembled inside yt-dlp.
                      </p>
                    </div>
                    <div className="stamp-top-bar">
                      <BrandMark />
                      <span className="stamp-num">02</span>
                    </div>
                  </div>
                </article>

                <article className="stamp-card">
                  <div className="stamp-card-body">
                    <div className="stamp-top-bar">
                      <BrandMark />
                      <span className="stamp-num">03</span>
                    </div>
                    <div>
                      <h3 className="stamp-title">Resumable direct save.</h3>
                      <p className="stamp-copy">
                        Pulls the file in checked pieces that retry on their own, then removes temp files right after.
                      </p>
                    </div>
                  </div>
                  <div className="stamp-art">
                    <StampArtTerraces />
                  </div>
                </article>
              </div>
            </section>

            <section id="about" className="sec about-sec" aria-labelledby="about-heading">
              <h2 className="stamps-heading" id="about-heading">
                {seoPage.path === "/" ? "A free video downloader with no ads" : `${seoPage.h1}: free, no ads`}
              </h2>
              {seoPage.intro.map((para) => (
                <p className="about-copy" key={para.slice(0, 40)}>
                  {para}
                </p>
              ))}
            </section>

            <section id="steps" className="sec" aria-labelledby="steps-heading">
              <div className="stamps-header">
                <h2 className="stamps-heading" id="steps-heading">
                  Three steps
                </h2>
                <span className="stamps-meta mono">No sign-up needed</span>
              </div>
              <ol className="steps">
                {STEPS.map((st) => (
                  <li className="step" key={st.n}>
                    <span className="step-num mono">{st.n}</span>
                    <h3 className="step-title">{st.title}</h3>
                    <p className="step-copy">{st.copy}</p>
                  </li>
                ))}
              </ol>
            </section>

            <section id="formats" className="sec" aria-labelledby="formats-heading">
              <div className="stamps-header">
                <h2 className="stamps-heading" id="formats-heading">
                  What you can save
                </h2>
                <span className="stamps-meta mono">Pick per download</span>
              </div>
              <div className="formats">
                {FORMATS.map((f) => (
                  <article className="format-card" key={f.tag}>
                    <div className="format-top">
                      <span className="format-tag mono">{f.tag}</span>
                      <span className="format-spec mono">{f.spec}</span>
                    </div>
                    <h3 className="format-title">{f.title}</h3>
                    <p className="format-copy">{f.copy}</p>
                  </article>
                ))}
              </div>
            </section>

            <section id="sites" className="sec" aria-labelledby="sites-heading">
              <div className="stamps-header">
                <h2 className="stamps-heading" id="sites-heading">
                  Works with
                </h2>
                <span className="stamps-meta mono">Powered by yt-dlp</span>
              </div>
              <ul className="sites">
                {PLATFORMS.map((p) => (
                  <li className="site-chip" key={p}>
                    {p}
                  </li>
                ))}
                <li className="site-chip site-chip-more">+ 1,000 more</li>
              </ul>
            </section>

            <section id="faq" className="sec" aria-labelledby="faq-heading">
              <div className="stamps-header">
                <h2 className="stamps-heading" id="faq-heading">
                  Questions
                </h2>
              </div>
              <div className="faq">
                {[...seoPage.faqs, ...SHARED_FAQS].map((f) => (
                  <details className="faq-item" key={f.q}>
                    <summary className="faq-q">
                      <span>{f.q}</span>
                      <span className="faq-icon" aria-hidden="true" />
                    </summary>
                    <p className="faq-a">{f.a}</p>
                  </details>
                ))}
              </div>
            </section>

            <section id="downloaders" className="sec" aria-labelledby="downloaders-heading">
              <div className="stamps-header">
                <h2 className="stamps-heading" id="downloaders-heading">
                  Popular downloaders
                </h2>
                <span className="stamps-meta mono">All free, no ads</span>
              </div>
              <ul className="sites">
                {SEO_PAGES.filter((p) => p.path !== seoPage.path).map((p) => (
                  <li key={p.path}>
                    <a className="site-chip site-link" href={p.path}>
                      {p.linkLabel}
                    </a>
                  </li>
                ))}
              </ul>
            </section>

            <section className="sec oss-band" aria-labelledby="oss-heading">
              <div>
                <h2 className="oss-heading" id="oss-heading">
                  Open source. Yours to run.
                </h2>
                <p className="oss-copy">
                  MIT licensed. Self-host the web app and the Telegram bot on Cloudflare and Railway.
                </p>
              </div>
              <div className="oss-actions">
                <a
                  className="footer-btn"
                  href="https://github.com/zidhuxdev/Media-Licker"
                  target="_blank"
                  rel="noreferrer"
                >
                  <IconGitHub />
                  <span>View on GitHub</span>
                </a>
                <a
                  className="footer-btn"
                  href="https://github.com/zidhuxdev/Media-Licker/tree/main/bot#readme"
                  target="_blank"
                  rel="noreferrer"
                >
                  <span>Setup guide</span>
                </a>
              </div>
            </section>
          </>
        )}
      </main>

      <footer className="site-footer">
        <div className="site-footer-inner">
          <div className="site-footer-brand">
            <a
              className="logo"
              href="/"
              onClick={(e) => {
                e.preventDefault();
                navigateHome();
                window.scrollTo({ top: 0, behavior: "smooth" });
              }}
            >
              <span className="logo-mark">
                <BrandMark size={26} />
              </span>
              <span className="logo-word">Media <span className="logo-accent">Licker</span></span>
            </a>
            <p className="site-footer-tag">
              Paste a link, pick a quality, save it. Free, no ads, open source.
            </p>
            <a
              className="footer-btn"
              href="https://github.com/zidhuxdev/Media-Licker"
              target="_blank"
              rel="noreferrer"
            >
              <IconGitHub />
              <span>Star on GitHub</span>
            </a>
          </div>

          <nav className="site-footer-cols" aria-label="Footer">
            <div className="site-footer-col">
              <h3>Product</h3>
              <ul>
                <li><a href="/#how">How it works</a></li>
                <li><a href="/#formats">Formats</a></li>
                <li><a href="/#sites">Supported sites</a></li>
                <li><a href="/#faq">FAQ</a></li>
              </ul>
            </div>
            <div className="site-footer-col">
              <h3>Project</h3>
              <ul>
                <li>
                  <a href="https://github.com/zidhuxdev/Media-Licker" target="_blank" rel="noreferrer">Source code</a>
                </li>
                <li>
                  <a href="https://github.com/zidhuxdev/Media-Licker/tree/main/bot#readme" target="_blank" rel="noreferrer">Setup guide</a>
                </li>
                <li>
                  <a href="https://github.com/zidhuxdev/Media-Licker/issues" target="_blank" rel="noreferrer">Report an issue</a>
                </li>
                <li>
                  <a href="https://zidhuxd.com/contact" target="_blank" rel="noreferrer">Contact</a>
                </li>
              </ul>
            </div>
          </nav>
        </div>

        <div className="site-footer-bottom">
          <span>© {new Date().getFullYear()} Media Licker · MIT License</span>
          <div className="site-footer-credit">
            <span>
              Built by{" "}
              <a href="https://github.com/zidhuxdev" target="_blank" rel="noreferrer author">
                Sidharth S (@zidhuxd)
              </a>
            </span>
            <span className="site-footer-meta">
              <a href="https://zidhuxd.com/contact" target="_blank" rel="noreferrer">
                Contact
              </a>
            </span>
          </div>
        </div>
      </footer>
    </div>
  );
}
