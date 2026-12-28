import { useCallback, useEffect, useRef, useState } from 'react';
import {
  ArrowDownLeft,
  ArrowLeft,
  ArrowUpRight,
  Camera,
  Check,
  Copy,
  ExternalLink,
  File as FileIcon,
  FolderOpen,
  Image as ImageIcon,
  MessageSquare,
  Pause,
  Pencil,
  Play,
  QrCode,
  Radar,
  Send,
  Share2,
  ShieldCheck,
  Smartphone,
  Trash2,
  Users,
  Wifi,
  WifiOff,
  X,
} from 'lucide-react';
import QRCode from 'qrcode';
import jsQR from 'jsqr';
import {
  formatEtaShort,
  formatSpeed,
  isNativeAndroid,
  nativeBridge,
  parseHotspotQrPayload,
  subscribeNativeEvents,
  type NearbyDevice,
  type NearbyIncomingTransfer,
  type NearbyPairRequest,
  type NearbyStateSnapshot,
  type NearbyTextMessage,
  type NearbyTransfer,
} from '../nativeBridge';
import { formatBytes } from '../utils';
import { Switch } from './Switch';

interface NearbyViewProps {
  myName: string;
  standalone?: boolean;
  onBack?: () => void;
  onOpenOfflineRoom: (peerName?: string) => void;
  onOpenManualOffline?: () => void;
  onNotify: (message: string, tone?: 'info' | 'success' | 'error') => void;
}

export function NearbyView({
  myName,
  standalone = false,
  onBack,
  onOpenOfflineRoom,
  onOpenManualOffline,
  onNotify,
}: NearbyViewProps) {
  const isAndroid = isNativeAndroid();
  const [snap, setSnap] = useState<NearbyStateSnapshot>(() => nativeBridge.getState());
  const [editingName, setEditingName] = useState(false);
  const [nameDraft, setNameDraft] = useState(() => snap.deviceName || myName || 'Android Phone');
  const [pairRequest, setPairRequest] = useState<NearbyPairRequest | null>(null);
  const [incomingTransfer, setIncomingTransfer] = useState<NearbyIncomingTransfer | null>(null);
  const [textMessages, setTextMessages] = useState<NearbyTextMessage[]>([]);
  const [textDraft, setTextDraft] = useState('');
  const [showHotspotSheet, setShowHotspotSheet] = useState(false);
  const [hotspotQrUrl, setHotspotQrUrl] = useState('');
  const [copiedPass, setCopiedPass] = useState(false);
  const [showScanner, setShowScanner] = useState(false);
  const [manualQrInput, setManualQrInput] = useState('');
  const [scannerError, setScannerError] = useState('');

  const videoRef = useRef<HTMLVideoElement | null>(null);
  const canvasRef = useRef<HTMLCanvasElement | null>(null);
  const scanStreamRef = useRef<MediaStream | null>(null);
  const scanRafRef = useRef<number | null>(null);

  // Sync device name on mount if empty inside Android
  useEffect(() => {
    if (!isAndroid) return;
    if (!snap.deviceName && myName) {
      nativeBridge.setDeviceName(myName);
    }
    setSnap(nativeBridge.getState());
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [isAndroid]);

  // Subscribe to native Kotlin events
  useEffect(() => {
    if (!isAndroid) return;
    return subscribeNativeEvents((event) => {
      if (event.type === 'state') {
        setSnap(event.data);
        if (event.data.deviceName && !editingName) {
          setNameDraft(event.data.deviceName);
        }
      } else if (event.type === 'transfer') {
        setSnap((prev) => {
          const idx = prev.transfers.findIndex((t) => t.id === event.data.id);
          const next = [...prev.transfers];
          if (idx >= 0) next[idx] = event.data;
          else next.unshift(event.data);
          return { ...prev, transfers: next };
        });
      } else if (event.type === 'pair-request') {
        setPairRequest(event.data);
      } else if (event.type === 'incoming-transfer') {
        setIncomingTransfer(event.data);
      } else if (event.type === 'text-message') {
        setTextMessages((prev) => [...prev.slice(-49), event.data]);
      } else if (event.type === 'shared-files') {
        onNotify(`${event.data.label} ready to send — tap Send shared files below.`, 'info');
      } else if (event.type === 'toast') {
        onNotify(event.data.message, event.data.tone || 'info');
      }
    });
  }, [editingName, isAndroid, onNotify]);

  // Generate QR image whenever hotspot becomes active
  useEffect(() => {
    const payload = snap.hotspot?.qrPayload;
    if (!snap.hotspot?.active || !payload) {
      setHotspotQrUrl('');
      return;
    }
    let cancelled = false;
    void QRCode.toDataURL(payload, {
      width: 260,
      margin: 2,
      errorCorrectionLevel: 'M',
      color: { dark: '#111827', light: '#FFFFFF' },
    })
      .then((url) => {
        if (!cancelled) setHotspotQrUrl(url);
      })
      .catch(() => {
        if (!cancelled) setHotspotQrUrl('');
      });
    return () => {
      cancelled = true;
    };
  }, [snap.hotspot?.active, snap.hotspot?.qrPayload]);

  // Stop camera QR scanner cleanly
  const stopScanner = useCallback(() => {
    if (scanRafRef.current !== null) {
      cancelAnimationFrame(scanRafRef.current);
      scanRafRef.current = null;
    }
    if (scanStreamRef.current) {
      scanStreamRef.current.getTracks().forEach((t) => t.stop());
      scanStreamRef.current = null;
    }
    setShowScanner(false);
    setScannerError('');
  }, []);

  useEffect(() => {
    return () => {
      stopScanner();
    };
  }, [stopScanner]);

  const startQrScanner = useCallback(async () => {
    setScannerError('');
    setShowScanner(true);
    try {
      const stream = await navigator.mediaDevices.getUserMedia({
        video: { facingMode: { ideal: 'environment' } },
        audio: false,
      });
      scanStreamRef.current = stream;
      const video = videoRef.current;
      if (video) {
        video.srcObject = stream;
        await video.play();
      }
      const tick = () => {
        const v = videoRef.current;
        const c = canvasRef.current;
        if (v && c && v.readyState >= 2) {
          c.width = v.videoWidth;
          c.height = v.videoHeight;
          const ctx = c.getContext('2d');
          if (ctx) {
            ctx.drawImage(v, 0, 0, c.width, c.height);
            const img = ctx.getImageData(0, 0, c.width, c.height);
            const decoded = jsQR(img.data, img.width, img.height);
            if (decoded?.data) {
              const parsed = parseHotspotQrPayload(decoded.data);
              if (parsed) {
                stopScanner();
                nativeBridge.vibrate('success');
                nativeBridge.joinHotspotQr(decoded.data);
                onNotify(`Connecting to ${parsed.name} hotspot…`, 'info');
                return;
              }
            }
          }
        }
        scanRafRef.current = requestAnimationFrame(tick);
      };
      scanRafRef.current = requestAnimationFrame(tick);
    } catch {
      setScannerError('Camera permission unavailable. You can paste the hotspot code below.');
    }
  }, [onNotify, stopScanner]);

  const handleSaveName = () => {
    const clean = nameDraft.trim().slice(0, 32);
    if (!clean) return;
    nativeBridge.setDeviceName(clean);
    setEditingName(false);
    onNotify(`Device name updated to ${clean}`, 'success');
  };

  const handleToggleScan = () => {
    if (!isAndroid) {
      onNotify('Wi-Fi Direct radar scanning works inside the P2P Room Android app.', 'info');
      return;
    }
    if (!snap.permissions.granted) {
      nativeBridge.requestPermissions();
      return;
    }
    if (snap.scanning) {
      nativeBridge.stopDiscovery();
    } else {
      nativeBridge.startDiscovery();
    }
  };

  const handleSendText = () => {
    const clean = textDraft.trim();
    if (!clean) return;
    nativeBridge.sendText(clean);
    setTextDraft('');
  };

  const handleJoinManualQr = () => {
    const parsed = parseHotspotQrPayload(manualQrInput);
    if (!parsed) {
      onNotify('Invalid hotspot pairing code. Scan the QR code shown on the other phone.', 'error');
      return;
    }
    nativeBridge.joinHotspotQr(manualQrInput.trim());
    setManualQrInput('');
    setShowScanner(false);
    onNotify(`Connecting to ${parsed.name} hotspot…`, 'info');
  };

  const handleCopyHotspotCode = async () => {
    if (!snap.hotspot?.qrPayload) return;
    try {
      await navigator.clipboard.writeText(snap.hotspot.qrPayload);
      setCopiedPass(true);
      onNotify('Hotspot pairing code copied', 'success');
      setTimeout(() => setCopiedPass(false), 1800);
    } catch {
      onNotify('Could not access clipboard.', 'error');
    }
  };

  const connectedPeer = snap.connectedPeer;
  const activeTransfers = snap.transfers.filter(
    (t) => t.status === 'active' || t.status === 'queued' || t.status === 'awaiting-approval' || t.status === 'paused',
  );
  const completedTransfers = snap.transfers.filter(
    (t) => t.status === 'completed' || t.status === 'failed' || t.status === 'cancelled',
  );

  return (
    <div className="flex-1 min-h-0 flex flex-col bg-[var(--m3-surface)] text-[var(--m3-on-surface)] overflow-hidden">
      {/* Compact header when opened standalone from Lobby */}
      {standalone && (
        <header className="h-14 px-3 sm:px-6 border-b border-[var(--m3-outline-variant)] bg-[var(--m3-surface-card)] flex items-center justify-between gap-3 shrink-0">
          <div className="flex items-center gap-2 min-w-0">
            {onBack && (
              <button
                type="button"
                onClick={onBack}
                aria-label="Back to lobby"
                className="grid h-11 w-11 shrink-0 place-items-center rounded-xl text-[var(--m3-on-surface-variant)] hover:text-[var(--m3-on-surface)] m3-state cursor-pointer"
              >
                <ArrowLeft className="h-5 w-5" strokeWidth={1.9} />
              </button>
            )}
            <h1 className="font-display text-base font-semibold tracking-tight truncate">
              Nearby Share
            </h1>
            <span className="hidden sm:inline text-xs text-[var(--m3-on-surface-variant)] whitespace-nowrap">
              <span className="mx-1.5 opacity-45" aria-hidden="true">·</span>
              Offline Wi-Fi Direct
            </span>
          </div>
          {isAndroid && (
            <button
              type="button"
              onClick={() => {
                if (!snap.hotspot?.active) nativeBridge.startHotspot();
                setShowHotspotSheet(true);
              }}
              className="h-10 px-3.5 rounded-xl border border-[var(--m3-outline-variant)] bg-[var(--m3-surface-low)] text-[var(--m3-on-surface)] m3-state text-xs font-medium inline-flex items-center gap-1.5 whitespace-nowrap shrink-0 cursor-pointer"
            >
              <QrCode className="h-4 w-4" strokeWidth={1.85} />
              <span>Hotspot QR</span>
            </button>
          )}
        </header>
      )}

      {/* Main scrollable workspace */}
      <div className="flex-1 min-h-0 overflow-y-auto px-4 sm:px-6 lg:px-8 py-5 pb-24 lg:pb-8">
        <div className="max-w-6xl mx-auto space-y-5">
          {/* Web browser informational banner when outside native Android APK */}
          {!isAndroid && (
            <div className="rounded-3xl border border-[var(--m3-outline-variant)] bg-[var(--m3-surface-card)] p-5 sm:p-6 m3-elevated">
              <div className="flex flex-col sm:flex-row sm:items-center gap-4">
                <div className="grid h-12 w-12 shrink-0 place-items-center rounded-2xl bg-[var(--m3-primary-container)] text-[var(--m3-on-primary-container)]">
                  <Smartphone className="h-6 w-6" strokeWidth={1.85} />
                </div>
                <div className="min-w-0 flex-1">
                  <h2 className="font-display text-base font-semibold tracking-tight text-[var(--m3-on-surface)]">
                    Android app required for hardware Wi-Fi Direct
                  </h2>
                  <p className="mt-1 text-sm text-[var(--m3-on-surface-variant)] leading-relaxed">
                    Browsers cannot turn on Wi-Fi Direct or Local-Only Hotspot radios directly.
                    Install the P2P Room APK built by GitHub Actions on your Android phones for
                    zero-internet radar discovery and full-speed native file transfers.
                  </p>
                </div>
                {onOpenManualOffline && (
                  <button
                    type="button"
                    onClick={onOpenManualOffline}
                    className="h-11 px-5 rounded-xl m3-fab text-sm font-medium whitespace-nowrap shrink-0 cursor-pointer"
                  >
                    Use QR / Manual offline
                  </button>
                )}
              </div>
            </div>
          )}

          {/* Pending OS permissions banner (Android only) */}
          {isAndroid && (!snap.permissions.granted || snap.permissions.needsLocationToggle) && (
            <div className="rounded-3xl border border-amber-500/40 bg-[var(--m3-surface-card)] p-5 m3-elevated">
              <div className="flex flex-col sm:flex-row sm:items-center gap-4">
                <div className="grid h-11 w-11 shrink-0 place-items-center rounded-2xl bg-amber-500/15 text-amber-700 dark:text-amber-400">
                  <ShieldCheck className="h-5 w-5" strokeWidth={1.9} />
                </div>
                <div className="min-w-0 flex-1">
                  <h2 className="font-display text-sm font-semibold text-[var(--m3-on-surface)]">
                    {snap.permissions.needsLocationToggle
                      ? 'Turn on device Location for Wi-Fi scanning'
                      : 'Allow nearby Wi-Fi permissions'}
                  </h2>
                  <p className="mt-1 text-xs text-[var(--m3-on-surface-variant)] leading-relaxed">
                    {snap.permissions.needsLocationToggle
                      ? 'Android requires the Location switch to be on while scanning for nearby Wi-Fi Direct devices. No GPS data is ever sent online.'
                      : 'P2P Room needs Nearby Wi-Fi Devices (or Location on Android 8–12) and Notifications to discover phones and keep high-speed transfers running in the background.'}
                  </p>
                </div>
                <div className="flex items-center gap-2 shrink-0">
                  {snap.permissions.needsLocationToggle ? (
                    <button
                      type="button"
                      onClick={() => nativeBridge.openLocationSettings()}
                      className="h-11 px-4 rounded-xl m3-fab text-xs font-medium whitespace-nowrap cursor-pointer"
                    >
                      Open Location
                    </button>
                  ) : (
                    <>
                      <button
                        type="button"
                        onClick={() => nativeBridge.openAppSettings()}
                        className="h-11 px-4 rounded-xl border border-[var(--m3-outline-variant)] bg-[var(--m3-surface-low)] text-[var(--m3-on-surface)] m3-state text-xs font-medium whitespace-nowrap cursor-pointer"
                      >
                        App settings
                      </button>
                      <button
                        type="button"
                        onClick={() => nativeBridge.requestPermissions()}
                        className="h-11 px-4 rounded-xl m3-fab text-xs font-medium whitespace-nowrap cursor-pointer"
                      >
                        Grant access
                      </button>
                    </>
                  )}
                </div>
              </div>
            </div>
          )}

          {/* Wi-Fi disabled warning */}
          {isAndroid && !snap.wifiEnabled && (
            <div className="rounded-2xl border border-red-500/35 bg-[var(--m3-surface-card)] px-4 py-3.5 flex items-center justify-between gap-3">
              <div className="flex items-center gap-3 min-w-0">
                <WifiOff className="h-5 w-5 text-red-600 dark:text-red-400 shrink-0" strokeWidth={1.9} />
                <p className="text-xs sm:text-sm text-[var(--m3-on-surface)]">
                  Wi-Fi is turned off. Turn on Wi-Fi (no router or internet needed) to search nearby.
                </p>
              </div>
              <button
                type="button"
                onClick={() => nativeBridge.openWifiSettings()}
                className="h-10 px-3.5 rounded-xl bg-[var(--m3-secondary-container)] text-[var(--m3-on-secondary-container)] text-xs font-medium whitespace-nowrap shrink-0 cursor-pointer"
              >
                Wi-Fi settings
              </button>
            </div>
          )}

          {/* Pending Share Target files banner (ACTION_SEND / ACTION_SEND_MULTIPLE) */}
          {isAndroid && snap.pendingShareCount > 0 && (
            <div className="rounded-2xl border border-[var(--m3-primary)]/40 bg-[var(--m3-primary-container)]/50 px-4 py-3.5 flex flex-wrap items-center justify-between gap-3">
              <div className="min-w-0">
                <div className="font-display text-sm font-semibold text-[var(--m3-on-surface)]">
                  {snap.pendingShareCount} shared {snap.pendingShareCount === 1 ? 'item' : 'items'} queued
                </div>
                <div className="text-xs text-[var(--m3-on-surface-variant)]">
                  {connectedPeer
                    ? `Ready to send at full speed to ${connectedPeer.name}.`
                    : 'Connect to a nearby phone below, then tap Send now.'}
                </div>
              </div>
              {connectedPeer && (
                <button
                  type="button"
                  onClick={() => nativeBridge.sendPendingSharedFiles()}
                  className="h-11 px-4 rounded-xl m3-fab text-xs font-medium inline-flex items-center gap-1.5 whitespace-nowrap cursor-pointer"
                >
                  <Send className="h-4 w-4" strokeWidth={2} />
                  <span>Send now</span>
                </button>
              )}
            </div>
          )}

          {/* Two-column desktop layout, stacked cleanly on mobile */}
          <div className="grid grid-cols-1 lg:grid-cols-[minmax(0,1fr)_minmax(0,1.15fr)] gap-5 items-start">
            {/* LEFT COLUMN: Radar, visibility, device identity & discovered peers */}
            <section className="rounded-3xl bg-[var(--m3-surface-card)] border border-[var(--m3-outline-variant)] p-5 sm:p-6 m3-elevated">
              {/* Device identity & visibility toggle */}
              <div className="flex items-start justify-between gap-3">
                <div className="min-w-0 flex-1">
                  {editingName ? (
                    <div className="flex items-center gap-2">
                      <input
                        type="text"
                        value={nameDraft}
                        onChange={(e) => setNameDraft(e.target.value)}
                        onKeyDown={(e) => {
                          if (e.key === 'Enter') handleSaveName();
                          if (e.key === 'Escape') setEditingName(false);
                        }}
                        maxLength={32}
                        aria-label="Device name"
                        className="h-10 min-w-0 flex-1 rounded-xl border border-[var(--m3-primary)] bg-[var(--m3-surface-low)] px-3 text-sm text-[var(--m3-on-surface)] outline-none"
                      />
                      <button
                        type="button"
                        onClick={handleSaveName}
                        aria-label="Save device name"
                        className="grid h-10 w-10 shrink-0 place-items-center rounded-xl m3-fab cursor-pointer"
                      >
                        <Check className="h-4 w-4" strokeWidth={2.2} />
                      </button>
                    </div>
                  ) : (
                    <div className="flex items-center gap-2 min-w-0">
                      <h2 className="font-display text-lg font-semibold tracking-tight truncate">
                        {snap.deviceName || myName || 'This device'}
                      </h2>
                      {isAndroid && (
                        <button
                          type="button"
                          onClick={() => {
                            setNameDraft(snap.deviceName || myName || '');
                            setEditingName(true);
                          }}
                          aria-label="Edit device name"
                          className="grid h-9 w-9 shrink-0 place-items-center rounded-lg text-[var(--m3-on-surface-variant)] hover:text-[var(--m3-on-surface)] m3-state cursor-pointer"
                        >
                          <Pencil className="h-3.5 w-3.5" strokeWidth={1.9} />
                        </button>
                      )}
                    </div>
                  )}
                  <p className="mt-0.5 text-xs text-[var(--m3-on-surface-variant)]">
                    {snap.connectedPeer
                      ? `Connected via ${snap.transport === 'hotspot' ? 'Local Hotspot' : 'Wi-Fi Direct'}`
                      : snap.scanning
                        ? 'Searching for nearby P2P Room phones…'
                        : snap.visible
                          ? 'Visible to nearby phones'
                          : 'Hidden · turn on visibility to be found'}
                  </p>
                </div>

                {isAndroid && (
                  <div className="flex items-center gap-2 shrink-0 pt-0.5">
                    <span className="text-xs text-[var(--m3-on-surface-variant)]">Visible</span>
                    <Switch
                      checked={snap.visible}
                      onChange={(checked) => nativeBridge.setVisible(checked)}
                      ariaLabel="Toggle device visibility"
                    />
                  </div>
                )}
              </div>

              {/* Radar visualizer */}
              <div className="mt-6 flex flex-col items-center justify-center">
                <div className="relative h-48 w-48 grid place-items-center">
                  {/* Static hairline guide rings */}
                  <div className="absolute inset-0 rounded-full border border-[var(--m3-outline-variant)]/60" />
                  <div className="absolute inset-7 rounded-full border border-[var(--m3-outline-variant)]/50" />
                  <div className="absolute inset-14 rounded-full border border-[var(--m3-outline-variant)]/40" />

                  {/* Active compositor-only sweep rings */}
                  {snap.scanning && (
                    <>
                      <span
                        className="absolute inset-0 rounded-full border-2 border-[var(--m3-primary)]/45 animate-nearby-radar"
                        aria-hidden="true"
                      />
                      <span
                        className="absolute inset-0 rounded-full border-2 border-[var(--m3-primary)]/35 animate-nearby-radar"
                        style={{ animationDelay: '0.95s' }}
                        aria-hidden="true"
                      />
                      <span
                        className="absolute inset-0 rounded-full border-2 border-[var(--m3-primary)]/25 animate-nearby-radar"
                        style={{ animationDelay: '1.9s' }}
                        aria-hidden="true"
                      />
                    </>
                  )}

                  <button
                    type="button"
                    onClick={handleToggleScan}
                    className={`relative z-10 h-20 w-20 rounded-full grid place-items-center transition-transform active:scale-95 cursor-pointer ${
                      snap.scanning || connectedPeer ? 'm3-fab' : 'm3-tonal-fab'
                    }`}
                    aria-label={snap.scanning ? 'Stop nearby search' : 'Search nearby devices'}
                  >
                    <Radar className="h-8 w-8" strokeWidth={1.85} />
                  </button>
                </div>

                <div className="mt-5 flex flex-wrap items-center justify-center gap-2 w-full">
                  <button
                    type="button"
                    onClick={handleToggleScan}
                    className={`h-11 px-5 rounded-xl text-sm font-medium whitespace-nowrap cursor-pointer ${
                      snap.scanning
                        ? 'bg-[var(--m3-secondary-container)] text-[var(--m3-on-secondary-container)] m3-state'
                        : 'm3-fab'
                    }`}
                  >
                    {snap.scanning ? 'Stop scanning' : 'Search nearby'}
                  </button>

                  {isAndroid && (
                    <button
                      type="button"
                      onClick={() => {
                        if (!snap.hotspot?.active) nativeBridge.startHotspot();
                        setShowHotspotSheet(true);
                      }}
                      className="h-11 px-4 rounded-xl border border-[var(--m3-outline-variant)] bg-[var(--m3-surface-low)] text-[var(--m3-on-surface)] m3-state text-sm font-medium inline-flex items-center gap-1.5 whitespace-nowrap cursor-pointer"
                    >
                      <Wifi className="h-4 w-4" strokeWidth={1.85} />
                      <span>{snap.hotspot?.active ? 'Hotspot QR' : 'Start hotspot'}</span>
                    </button>
                  )}

                  {isAndroid && (
                    <button
                      type="button"
                      onClick={() => void startQrScanner()}
                      className="h-11 px-4 rounded-xl border border-[var(--m3-outline-variant)] bg-[var(--m3-surface-low)] text-[var(--m3-on-surface)] m3-state text-sm font-medium inline-flex items-center gap-1.5 whitespace-nowrap cursor-pointer"
                    >
                      <Camera className="h-4 w-4" strokeWidth={1.85} />
                      <span>Scan QR</span>
                    </button>
                  )}
                </div>
              </div>

              {/* Discovered devices list */}
              <div className="mt-6 pt-5 border-t border-[var(--m3-outline-variant)]/80">
                <div className="flex items-baseline justify-between gap-2 mb-2">
                  <h3 className="font-display text-sm font-semibold text-[var(--m3-on-surface)]">
                    Nearby devices
                  </h3>
                  <span className="text-xs text-[var(--m3-on-surface-variant)] tabular-nums">
                    {snap.peers.length} found
                  </span>
                </div>

                {snap.peers.length === 0 ? (
                  <p className="py-6 text-center text-xs text-[var(--m3-on-surface-variant)] leading-relaxed">
                    {snap.scanning
                      ? 'Keep both phones unlocked with P2P Room Nearby open. If a device does not appear, use Start hotspot + Scan QR.'
                      : isAndroid
                        ? 'Tap Search nearby to discover phones over Wi-Fi Direct without internet.'
                        : 'On Android, discovered phones appear here for one-tap offline pairing.'}
                  </p>
                ) : (
                  <ul className="divide-y divide-[var(--m3-outline-variant)]/60">
                    {snap.peers.map((peer: NearbyDevice) => {
                      const isConnected = peer.status === 'connected';
                      const isConnecting = peer.status === 'connecting' || peer.status === 'invited';
                      return (
                        <li key={peer.id}>
                          <button
                            type="button"
                            disabled={isConnecting}
                            onClick={() => {
                              if (isConnected) nativeBridge.disconnectPeer();
                              else nativeBridge.connectPeer(peer.id);
                            }}
                            className="w-full min-h-[60px] py-3 px-2 -mx-2 rounded-2xl flex items-center gap-3 text-left m3-state disabled:opacity-65 cursor-pointer"
                          >
                            <div
                              className={`grid h-10 w-10 shrink-0 place-items-center rounded-xl ${
                                isConnected
                                  ? 'bg-[var(--m3-primary)] text-[var(--m3-on-primary)]'
                                  : 'bg-[var(--m3-primary-container)] text-[var(--m3-on-primary-container)]'
                              }`}
                            >
                              <Smartphone className="h-5 w-5" strokeWidth={1.85} />
                            </div>
                            <div className="min-w-0 flex-1">
                              <div className="font-display text-sm font-semibold truncate text-[var(--m3-on-surface)]">
                                {peer.name}
                              </div>
                              <div className="text-xs text-[var(--m3-on-surface-variant)] truncate">
                                {peer.transport === 'hotspot' ? 'Local Hotspot' : 'Wi-Fi Direct'}
                                <span aria-hidden="true" className="mx-1.5 opacity-45">·</span>
                                {isConnected
                                  ? 'Connected'
                                  : isConnecting
                                    ? 'Connecting…'
                                    : 'Tap to connect'}
                              </div>
                            </div>
                            <span
                              className={`text-xs font-medium shrink-0 px-3 py-1.5 rounded-lg ${
                                isConnected
                                  ? 'bg-[var(--m3-secondary-container)] text-[var(--m3-on-secondary-container)]'
                                  : 'text-[var(--m3-primary)]'
                              }`}
                            >
                              {isConnected ? 'Disconnect' : isConnecting ? 'Pairing…' : 'Connect'}
                            </span>
                          </button>
                        </li>
                      );
                    })}
                  </ul>
                )}
              </div>
            </section>

            {/* RIGHT COLUMN: Connected session actions, text beam, offline room & transfers */}
            <div className="space-y-5">
              {/* Connected Peer & Quick High-Speed Actions */}
              <section className="rounded-3xl bg-[var(--m3-surface-card)] border border-[var(--m3-outline-variant)] p-5 sm:p-6 m3-elevated">
                <div className="flex flex-wrap items-start justify-between gap-3">
                  <div className="min-w-0">
                    <h2 className="font-display text-base font-semibold tracking-tight text-[var(--m3-on-surface)]">
                      {connectedPeer ? connectedPeer.name : 'Direct transfer'}
                    </h2>
                    <p className="mt-0.5 text-xs text-[var(--m3-on-surface-variant)]">
                      {connectedPeer
                        ? `Native TCP link · Saves straight to Downloads/P2P Room`
                        : 'Pair with a nearby phone to send files, folders, text, or launch an offline room'}
                    </p>
                  </div>

                  {connectedPeer && (
                    <button
                      type="button"
                      onClick={() => nativeBridge.disconnectPeer()}
                      className="h-9 px-3 rounded-xl border border-[var(--m3-outline-variant)] bg-[var(--m3-surface-low)] text-xs font-medium text-[var(--m3-on-surface-variant)] hover:text-[var(--m3-on-surface)] m3-state cursor-pointer whitespace-nowrap"
                    >
                      Disconnect
                    </button>
                  )}
                </div>

                {/* Primary send grid (>= 48px touch targets) */}
                <div className="mt-4 grid grid-cols-2 sm:grid-cols-4 gap-2">
                  <button
                    type="button"
                    disabled={!isAndroid || !connectedPeer}
                    onClick={() => nativeBridge.pickAndSendFiles()}
                    className="min-h-[56px] rounded-2xl border border-[var(--m3-outline-variant)] bg-[var(--m3-surface-low)] hover:bg-[var(--m3-surface-container)] disabled:opacity-45 disabled:pointer-events-none px-3 py-2.5 flex flex-col items-center justify-center gap-1 text-xs font-medium text-[var(--m3-on-surface)] m3-state cursor-pointer"
                  >
                    <FileIcon className="h-4 w-4 text-[var(--m3-primary)]" strokeWidth={1.9} />
                    <span>Files</span>
                  </button>
                  <button
                    type="button"
                    disabled={!isAndroid || !connectedPeer}
                    onClick={() => nativeBridge.pickAndSendMedia()}
                    className="min-h-[56px] rounded-2xl border border-[var(--m3-outline-variant)] bg-[var(--m3-surface-low)] hover:bg-[var(--m3-surface-container)] disabled:opacity-45 disabled:pointer-events-none px-3 py-2.5 flex flex-col items-center justify-center gap-1 text-xs font-medium text-[var(--m3-on-surface)] m3-state cursor-pointer"
                  >
                    <ImageIcon className="h-4 w-4 text-[var(--m3-primary)]" strokeWidth={1.9} />
                    <span>Media</span>
                  </button>
                  <button
                    type="button"
                    disabled={!isAndroid || !connectedPeer}
                    onClick={() => nativeBridge.pickAndSendFolder()}
                    className="min-h-[56px] rounded-2xl border border-[var(--m3-outline-variant)] bg-[var(--m3-surface-low)] hover:bg-[var(--m3-surface-container)] disabled:opacity-45 disabled:pointer-events-none px-3 py-2.5 flex flex-col items-center justify-center gap-1 text-xs font-medium text-[var(--m3-on-surface)] m3-state cursor-pointer"
                  >
                    <FolderOpen className="h-4 w-4 text-[var(--m3-primary)]" strokeWidth={1.9} />
                    <span>Folder</span>
                  </button>
                  <button
                    type="button"
                    disabled={!isAndroid || !connectedPeer}
                    onClick={() => onOpenOfflineRoom(connectedPeer?.name)}
                    className="min-h-[56px] rounded-2xl m3-fab disabled:opacity-45 disabled:pointer-events-none px-3 py-2.5 flex flex-col items-center justify-center gap-1 text-xs font-medium cursor-pointer"
                  >
                    <Users className="h-4 w-4" strokeWidth={2} />
                    <span className="whitespace-nowrap">Offline room</span>
                  </button>
                </div>

                {/* Instant text / link beam */}
                <div className="mt-4 pt-4 border-t border-[var(--m3-outline-variant)]/70">
                  <div className="flex items-center gap-2">
                    <input
                      type="text"
                      value={textDraft}
                      disabled={!isAndroid || !connectedPeer}
                      onChange={(e) => setTextDraft(e.target.value)}
                      onKeyDown={(e) => {
                        if (e.key === 'Enter') handleSendText();
                      }}
                      placeholder={
                        connectedPeer
                          ? `Send instant text or link to ${connectedPeer.name}…`
                          : 'Connect to send instant text or links'
                      }
                      aria-label="Send offline text message"
                      className="h-11 min-w-0 flex-1 rounded-xl border border-[var(--m3-outline-variant)] bg-[var(--m3-surface-low)] px-3.5 text-sm text-[var(--m3-on-surface)] placeholder:text-[var(--m3-on-surface-variant)]/75 outline-none focus:border-[var(--m3-primary)] disabled:opacity-50"
                    />
                    <button
                      type="button"
                      disabled={!isAndroid || !connectedPeer || !textDraft.trim()}
                      onClick={handleSendText}
                      aria-label="Send text"
                      className="grid h-11 w-11 shrink-0 place-items-center rounded-xl m3-fab disabled:opacity-40 disabled:pointer-events-none cursor-pointer"
                    >
                      <Send className="h-4 w-4" strokeWidth={2} />
                    </button>
                  </div>

                  {textMessages.length > 0 && (
                    <div className="mt-3 max-h-40 overflow-y-auto space-y-1.5 pr-1">
                      {textMessages.slice(-6).map((msg) => (
                        <div
                          key={msg.id}
                          className={`rounded-xl px-3 py-2 text-xs flex items-start justify-between gap-2 ${
                            msg.direction === 'out'
                              ? 'bg-[var(--m3-primary-container)] text-[var(--m3-on-primary-container)]'
                              : 'bg-[var(--m3-surface-low)] text-[var(--m3-on-surface)]'
                          }`}
                        >
                          <div className="min-w-0 flex-1">
                            <span className="font-semibold mr-1.5">
                              {msg.direction === 'out' ? 'You' : msg.peerName}:
                            </span>
                            <span className="break-words select-text">{msg.text}</span>
                          </div>
                          <button
                            type="button"
                            onClick={() => {
                              void navigator.clipboard?.writeText(msg.text);
                              onNotify('Copied text', 'success');
                            }}
                            aria-label="Copy message"
                            className="shrink-0 opacity-70 hover:opacity-100 cursor-pointer"
                          >
                            <Copy className="h-3.5 w-3.5" strokeWidth={1.9} />
                          </button>
                        </div>
                      ))}
                    </div>
                  )}
                </div>
              </section>

              {/* High-speed transfers queue */}
              <section className="rounded-3xl bg-[var(--m3-surface-card)] border border-[var(--m3-outline-variant)] p-5 sm:p-6 m3-elevated">
                <div className="flex items-center justify-between gap-2 mb-2">
                  <div className="flex items-baseline gap-2">
                    <h2 className="font-display text-base font-semibold tracking-tight text-[var(--m3-on-surface)]">
                      Transfers
                    </h2>
                    <span className="text-xs text-[var(--m3-on-surface-variant)] tabular-nums">
                      {activeTransfers.length > 0
                        ? `${activeTransfers.length} active`
                        : `${completedTransfers.length} history`}
                    </span>
                  </div>
                  {completedTransfers.length > 0 && isAndroid && (
                    <button
                      type="button"
                      onClick={() => nativeBridge.clearCompletedTransfers()}
                      className="h-8 px-2.5 rounded-lg text-xs text-[var(--m3-on-surface-variant)] hover:text-[var(--m3-on-surface)] inline-flex items-center gap-1 m3-state cursor-pointer"
                    >
                      <Trash2 className="h-3.5 w-3.5" strokeWidth={1.85} />
                      <span>Clear</span>
                    </button>
                  )}
                </div>

                {snap.transfers.length === 0 ? (
                  <p className="py-6 text-center text-xs text-[var(--m3-on-surface-variant)]">
                    No transfers yet. Files stream directly between storage and Wi-Fi sockets for
                    maximum speed.
                  </p>
                ) : (
                  <ul className="divide-y divide-[var(--m3-outline-variant)]/60">
                    {snap.transfers.map((item) => (
                      <TransferRow key={item.id} item={item} />
                    ))}
                  </ul>
                )}
              </section>

              {/* Offline Room quick explanation */}
              {connectedPeer && isAndroid && (
                <div className="rounded-2xl border border-[var(--m3-outline-variant)] bg-[var(--m3-surface-low)] px-4 py-3.5 flex items-center justify-between gap-3">
                  <div className="flex items-center gap-3 min-w-0">
                    <MessageSquare
                      className="h-4 w-4 text-[var(--m3-primary)] shrink-0"
                      strokeWidth={1.9}
                    />
                    <p className="text-xs text-[var(--m3-on-surface-variant)] truncate">
                      Want video calls, chat, voice notes, or Tic-Tac-Toe offline?
                    </p>
                  </div>
                  <button
                    type="button"
                    onClick={() => onOpenOfflineRoom(connectedPeer.name)}
                    className="h-9 px-3 rounded-xl bg-[var(--m3-primary-container)] text-[var(--m3-on-primary-container)] text-xs font-medium whitespace-nowrap shrink-0 cursor-pointer"
                  >
                    Open room
                  </button>
                </div>
              )}
            </div>
          </div>
        </div>
      </div>

      {/* Bottom sheet: Hotspot QR fallback */}
      {showHotspotSheet && (
        <div
          className="fixed inset-0 z-[700] flex items-end sm:items-center justify-center bg-black/50 backdrop-blur-sm p-0 sm:p-4"
          onClick={() => setShowHotspotSheet(false)}
        >
          <div
            role="dialog"
            aria-modal="true"
            aria-label="Local hotspot QR pairing"
            className="w-full sm:max-w-md rounded-t-3xl sm:rounded-3xl bg-[var(--m3-surface-card)] border border-[var(--m3-outline-variant)] p-5 sm:p-6 m3-elevated animate-pop-in"
            onClick={(e) => e.stopPropagation()}
          >
            <div className="w-10 h-1.5 rounded-full bg-[var(--m3-outline-variant)] mx-auto mb-4 sm:hidden" />
            <div className="flex items-start justify-between gap-3">
              <div>
                <h3 className="font-display text-base font-semibold tracking-tight">
                  Local-Only Hotspot
                </h3>
                <p className="mt-0.5 text-xs text-[var(--m3-on-surface-variant)]">
                  No internet needed. Scan this code from the other phone inside P2P Room.
                </p>
              </div>
              <button
                type="button"
                onClick={() => setShowHotspotSheet(false)}
                aria-label="Close hotspot sheet"
                className="grid h-9 w-9 shrink-0 place-items-center rounded-xl text-[var(--m3-on-surface-variant)] hover:text-[var(--m3-on-surface)] m3-state cursor-pointer"
              >
                <X className="h-4 w-4" strokeWidth={2} />
              </button>
            </div>

            {snap.hotspot?.active && hotspotQrUrl ? (
              <div className="mt-5 flex flex-col items-center">
                <div className="p-3 rounded-2xl bg-white border border-[var(--m3-outline-variant)] shadow-xs">
                  <img
                    src={hotspotQrUrl}
                    alt="Hotspot pairing QR code"
                    className="h-52 w-52 block"
                  />
                </div>
                <div className="mt-4 w-full rounded-2xl bg-[var(--m3-surface-low)] border border-[var(--m3-outline-variant)] p-3.5 space-y-1.5 font-mono text-xs tabular-nums">
                  <div className="flex justify-between gap-2">
                    <span className="text-[var(--m3-on-surface-variant)]">Network</span>
                    <span className="font-medium truncate">{snap.hotspot.ssid}</span>
                  </div>
                  <div className="flex justify-between gap-2">
                    <span className="text-[var(--m3-on-surface-variant)]">Password</span>
                    <span className="font-medium truncate select-all">
                      {snap.hotspot.passphrase}
                    </span>
                  </div>
                </div>
                <div className="mt-4 flex items-center gap-2 w-full">
                  <button
                    type="button"
                    onClick={() => void handleCopyHotspotCode()}
                    className="h-11 flex-1 rounded-xl border border-[var(--m3-outline-variant)] bg-[var(--m3-surface-low)] text-xs font-medium inline-flex items-center justify-center gap-1.5 m3-state cursor-pointer"
                  >
                    {copiedPass ? (
                      <Check className="h-4 w-4 text-emerald-600" strokeWidth={2} />
                    ) : (
                      <Copy className="h-4 w-4" strokeWidth={1.85} />
                    )}
                    <span>{copiedPass ? 'Copied' : 'Copy pairing code'}</span>
                  </button>
                  <button
                    type="button"
                    onClick={() => {
                      nativeBridge.stopHotspot();
                      setShowHotspotSheet(false);
                    }}
                    className="h-11 px-4 rounded-xl bg-red-500/15 text-red-700 dark:text-red-400 hover:bg-red-600 hover:text-white text-xs font-medium transition-colors cursor-pointer"
                  >
                    Stop
                  </button>
                </div>
              </div>
            ) : (
              <div className="mt-6 py-8 text-center">
                <Wifi className="h-8 w-8 mx-auto text-[var(--m3-primary)] mb-2" strokeWidth={1.8} />
                <p className="text-sm font-medium text-[var(--m3-on-surface)]">
                  Starting local hotspot…
                </p>
                <p className="mt-1 text-xs text-[var(--m3-on-surface-variant)]">
                  If Android asks, keep Wi-Fi enabled and wait a few seconds.
                </p>
              </div>
            )}
          </div>
        </div>
      )}

      {/* Bottom sheet: Scan Hotspot QR */}
      {showScanner && (
        <div
          className="fixed inset-0 z-[700] flex items-end sm:items-center justify-center bg-black/60 backdrop-blur-sm p-0 sm:p-4"
          onClick={stopScanner}
        >
          <div
            role="dialog"
            aria-modal="true"
            aria-label="Scan hotspot QR code"
            className="w-full sm:max-w-md rounded-t-3xl sm:rounded-3xl bg-[var(--m3-surface-card)] border border-[var(--m3-outline-variant)] p-5 sm:p-6 m3-elevated animate-pop-in"
            onClick={(e) => e.stopPropagation()}
          >
            <div className="w-10 h-1.5 rounded-full bg-[var(--m3-outline-variant)] mx-auto mb-4 sm:hidden" />
            <div className="flex items-start justify-between gap-3">
              <div>
                <h3 className="font-display text-base font-semibold tracking-tight">
                  Scan Hotspot QR
                </h3>
                <p className="mt-0.5 text-xs text-[var(--m3-on-surface-variant)]">
                  Point your camera at the QR code on the host phone.
                </p>
              </div>
              <button
                type="button"
                onClick={stopScanner}
                aria-label="Close scanner"
                className="grid h-9 w-9 shrink-0 place-items-center rounded-xl text-[var(--m3-on-surface-variant)] hover:text-[var(--m3-on-surface)] m3-state cursor-pointer"
              >
                <X className="h-4 w-4" strokeWidth={2} />
              </button>
            </div>

            <div className="mt-4 relative aspect-square w-full overflow-hidden rounded-2xl bg-black">
              <video ref={videoRef} playsInline muted className="h-full w-full object-cover" />
              <canvas ref={canvasRef} className="hidden" />
              {scannerError && (
                <div className="absolute inset-0 flex items-center justify-center bg-black/80 p-6 text-center text-xs text-white">
                  {scannerError}
                </div>
              )}
            </div>

            <div className="mt-4 flex items-center gap-2">
              <input
                type="text"
                value={manualQrInput}
                onChange={(e) => setManualQrInput(e.target.value)}
                placeholder="Or paste P2PNEARBY: code…"
                className="h-11 min-w-0 flex-1 rounded-xl border border-[var(--m3-outline-variant)] bg-[var(--m3-surface-low)] px-3 text-xs text-[var(--m3-on-surface)] outline-none focus:border-[var(--m3-primary)]"
              />
              <button
                type="button"
                onClick={handleJoinManualQr}
                className="h-11 px-4 rounded-xl m3-fab text-xs font-medium whitespace-nowrap cursor-pointer"
              >
                Join
              </button>
            </div>
          </div>
        </div>
      )}

      {/* Bottom sheet: Incoming Pair Request */}
      {pairRequest && (
        <div className="fixed inset-0 z-[720] flex items-end sm:items-center justify-center bg-black/50 backdrop-blur-sm p-0 sm:p-4">
          <div
            role="dialog"
            aria-modal="true"
            aria-label="Incoming pairing request"
            className="w-full sm:max-w-sm rounded-t-3xl sm:rounded-3xl bg-[var(--m3-surface-card)] border border-[var(--m3-outline-variant)] p-5 sm:p-6 m3-elevated animate-pop-in"
          >
            <div className="w-10 h-1.5 rounded-full bg-[var(--m3-outline-variant)] mx-auto mb-4 sm:hidden" />
            <h3 className="font-display text-base font-semibold tracking-tight">
              {pairRequest.peerName} wants to connect
            </h3>
            <p className="mt-1 text-xs text-[var(--m3-on-surface-variant)]">
              Direct offline link via{' '}
              {pairRequest.transport === 'hotspot' ? 'Local Hotspot' : 'Wi-Fi Direct'}. Accept only
              if you recognize this device.
            </p>
            <div className="mt-5 flex items-center gap-2">
              <button
                type="button"
                onClick={() => {
                  nativeBridge.respondPairRequest(pairRequest.requestId, false);
                  setPairRequest(null);
                }}
                className="h-12 flex-1 rounded-xl bg-[var(--m3-surface-container)] text-[var(--m3-on-surface)] text-sm font-medium m3-state cursor-pointer"
              >
                Decline
              </button>
              <button
                type="button"
                onClick={() => {
                  nativeBridge.respondPairRequest(pairRequest.requestId, true);
                  setPairRequest(null);
                }}
                className="h-12 flex-1 rounded-xl m3-fab text-sm font-medium cursor-pointer"
              >
                Accept
              </button>
            </div>
          </div>
        </div>
      )}

      {/* Bottom sheet: Incoming File Transfer */}
      {incomingTransfer && (
        <div className="fixed inset-0 z-[720] flex items-end sm:items-center justify-center bg-black/50 backdrop-blur-sm p-0 sm:p-4">
          <div
            role="dialog"
            aria-modal="true"
            aria-label="Incoming file transfer"
            className="w-full sm:max-w-sm rounded-t-3xl sm:rounded-3xl bg-[var(--m3-surface-card)] border border-[var(--m3-outline-variant)] p-5 sm:p-6 m3-elevated animate-pop-in"
          >
            <div className="w-10 h-1.5 rounded-full bg-[var(--m3-outline-variant)] mx-auto mb-4 sm:hidden" />
            <h3 className="font-display text-base font-semibold tracking-tight truncate">
              {incomingTransfer.fileName}
            </h3>
            <p className="mt-1 text-xs text-[var(--m3-on-surface-variant)] tabular-nums">
              From {incomingTransfer.peerName}
              <span aria-hidden="true" className="mx-1.5 opacity-45">·</span>
              {formatBytes(incomingTransfer.totalBytes)}
            </p>
            <p className="mt-2 text-xs text-[var(--m3-on-surface-variant)]">
              Saves straight to Downloads/P2P Room.
            </p>
            <div className="mt-5 flex items-center gap-2">
              <button
                type="button"
                onClick={() => {
                  nativeBridge.respondTransfer(incomingTransfer.transferId, false);
                  setIncomingTransfer(null);
                }}
                className="h-12 flex-1 rounded-xl bg-[var(--m3-surface-container)] text-[var(--m3-on-surface)] text-sm font-medium m3-state cursor-pointer"
              >
                Decline
              </button>
              <button
                type="button"
                onClick={() => {
                  nativeBridge.respondTransfer(incomingTransfer.transferId, true);
                  setIncomingTransfer(null);
                }}
                className="h-12 flex-1 rounded-xl m3-fab text-sm font-medium cursor-pointer"
              >
                Receive
              </button>
            </div>
          </div>
        </div>
      )}
    </div>
  );
}

function TransferRow({ item }: { item: NearbyTransfer }) {
  const pct =
    item.totalBytes > 0
      ? Math.min(100, Math.round((item.transferredBytes / item.totalBytes) * 100))
      : item.status === 'completed'
        ? 100
        : 0;

  const isActive = item.status === 'active';
  const isPaused = item.status === 'paused';
  const isDone = item.status === 'completed';
  const isFailed = item.status === 'failed' || item.status === 'cancelled';

  const statusText = isDone
    ? 'Saved'
    : isPaused
      ? 'Paused'
      : isFailed
        ? item.error || (item.status === 'cancelled' ? 'Cancelled' : 'Failed')
        : item.status === 'awaiting-approval'
          ? 'Waiting for approval…'
          : item.status === 'queued'
            ? 'Queued'
            : `${formatSpeed(item.speedBps)}${item.etaSeconds > 0 ? ` · ${formatEtaShort(item.etaSeconds)}` : ''}`;

  return (
    <li className="py-3.5">
      <div className="flex items-start gap-3">
        <div
          className={`grid h-10 w-10 shrink-0 place-items-center rounded-xl ${
            isDone
              ? 'bg-emerald-500/15 text-emerald-700 dark:text-emerald-400'
              : isFailed
                ? 'bg-red-500/15 text-red-700 dark:text-red-400'
                : 'bg-[var(--m3-primary-container)] text-[var(--m3-on-primary-container)]'
          }`}
        >
          {item.direction === 'send' ? (
            <ArrowUpRight className="h-4.5 w-4.5" strokeWidth={2} />
          ) : (
            <ArrowDownLeft className="h-4.5 w-4.5" strokeWidth={2} />
          )}
        </div>

        <div className="min-w-0 flex-1">
          <div className="flex items-baseline justify-between gap-2">
            <span className="font-display text-sm font-medium truncate text-[var(--m3-on-surface)]">
              {item.fileName}
            </span>
            <span className="text-xs font-mono tabular-nums text-[var(--m3-on-surface-variant)] shrink-0">
              {pct}%
            </span>
          </div>
          <div className="mt-0.5 text-xs text-[var(--m3-on-surface-variant)] tabular-nums truncate">
            {formatBytes(item.transferredBytes)} / {formatBytes(item.totalBytes)}
            <span aria-hidden="true" className="mx-1.5 opacity-45">·</span>
            {statusText}
          </div>

          {!isDone && !isFailed && (
            <div className="mt-2 h-1.5 w-full overflow-hidden rounded-full bg-[var(--m3-surface-container)]">
              <div
                className="h-full rounded-full bg-[var(--m3-primary)] transition-[transform] duration-150 origin-left"
                style={{ transform: `scaleX(${Math.max(0.02, pct / 100)})` }}
              />
            </div>
          )}

          <div className="mt-2 flex items-center gap-1.5">
            {(isActive || isPaused) && (
              <button
                type="button"
                onClick={() =>
                  isPaused
                    ? nativeBridge.resumeTransfer(item.id)
                    : nativeBridge.pauseTransfer(item.id)
                }
                className="h-9 px-3 rounded-lg bg-[var(--m3-surface-container)] text-xs font-medium inline-flex items-center gap-1 text-[var(--m3-on-surface)] m3-state cursor-pointer"
              >
                {isPaused ? (
                  <>
                    <Play className="h-3.5 w-3.5" strokeWidth={2} />
                    <span>Resume</span>
                  </>
                ) : (
                  <>
                    <Pause className="h-3.5 w-3.5" strokeWidth={2} />
                    <span>Pause</span>
                  </>
                )}
              </button>
            )}
            {(isActive || isPaused || item.status === 'queued' || item.status === 'awaiting-approval') && (
              <button
                type="button"
                onClick={() => nativeBridge.cancelTransfer(item.id)}
                className="h-9 px-3 rounded-lg bg-red-500/12 text-red-700 dark:text-red-400 text-xs font-medium inline-flex items-center gap-1 m3-state cursor-pointer"
              >
                <X className="h-3.5 w-3.5" strokeWidth={2} />
                <span>Cancel</span>
              </button>
            )}
            {isDone && item.direction === 'receive' && item.savedUri && (
              <>
                <button
                  type="button"
                  onClick={() => nativeBridge.openReceivedFile(item.savedUri!, item.mimeType)}
                  className="h-9 px-3 rounded-lg bg-[var(--m3-primary-container)] text-[var(--m3-on-primary-container)] text-xs font-medium inline-flex items-center gap-1 m3-state cursor-pointer"
                >
                  <ExternalLink className="h-3.5 w-3.5" strokeWidth={2} />
                  <span>Open</span>
                </button>
                <button
                  type="button"
                  onClick={() => nativeBridge.shareReceivedFile(item.savedUri!, item.mimeType)}
                  className="h-9 px-3 rounded-lg bg-[var(--m3-surface-container)] text-[var(--m3-on-surface)] text-xs font-medium inline-flex items-center gap-1 m3-state cursor-pointer"
                >
                  <Share2 className="h-3.5 w-3.5" strokeWidth={2} />
                  <span>Share</span>
                </button>
              </>
            )}
          </div>
        </div>
      </div>
    </li>
  );
}
