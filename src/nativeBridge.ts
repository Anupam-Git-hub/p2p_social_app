export type NearbyTransport = 'wifi-direct' | 'hotspot';
export type NearbyDeviceStatus = 'discovered' | 'connecting' | 'invited' | 'connected';
export type NearbyTransferStatus =
  | 'queued'
  | 'awaiting-approval'
  | 'active'
  | 'paused'
  | 'completed'
  | 'failed'
  | 'cancelled';

export interface NearbyDevice {
  id: string;
  name: string;
  address: string;
  transport: NearbyTransport;
  status: NearbyDeviceStatus;
  isGroupOwner?: boolean;
  signalLevel?: number;
}

export interface NearbyTransfer {
  id: string;
  direction: 'send' | 'receive';
  fileName: string;
  mimeType: string;
  totalBytes: number;
  transferredBytes: number;
  speedBps: number;
  etaSeconds: number;
  status: NearbyTransferStatus;
  peerName: string;
  savedUri?: string;
  error?: string;
  updatedAt: number;
}

export interface NearbyHotspotInfo {
  active: boolean;
  ssid: string;
  passphrase: string;
  hostIp: string;
  controlPort: number;
  dataPort: number;
  token: string;
  qrPayload: string;
}

export interface NearbyPairRequest {
  requestId: string;
  peerId: string;
  peerName: string;
  transport: NearbyTransport;
}

export interface NearbyIncomingTransfer {
  transferId: string;
  peerId: string;
  peerName: string;
  fileName: string;
  mimeType: string;
  totalBytes: number;
}

export interface NearbyPermissionsState {
  granted: boolean;
  missing: string[];
  needsLocationToggle: boolean;
  androidSdk: number;
}

export interface NearbyTextMessage {
  id: string;
  peerId: string;
  peerName: string;
  text: string;
  ts: number;
  direction: 'in' | 'out';
}

export interface NearbyRoomSignalEnvelope {
  fromId: string;
  fromName: string;
  room: string;
  type: 'hello' | 'signal' | 'leave';
  payload?: Record<string, unknown>;
}

export interface NearbyStateSnapshot {
  available: boolean;
  deviceName: string;
  visible: boolean;
  scanning: boolean;
  wifiEnabled: boolean;
  transport: NearbyTransport | null;
  connectedPeer: NearbyDevice | null;
  peers: NearbyDevice[];
  transfers: NearbyTransfer[];
  hotspot: NearbyHotspotInfo | null;
  permissions: NearbyPermissionsState;
  pendingShareCount: number;
}

export type NativeBridgeEvent =
  | { type: 'state'; data: NearbyStateSnapshot }
  | { type: 'transfer'; data: NearbyTransfer }
  | { type: 'pair-request'; data: NearbyPairRequest }
  | { type: 'incoming-transfer'; data: NearbyIncomingTransfer }
  | { type: 'text-message'; data: NearbyTextMessage }
  | { type: 'room-signal'; data: NearbyRoomSignalEnvelope }
  | { type: 'shared-files'; data: { count: number; label: string } }
  | { type: 'toast'; data: { message: string; tone?: 'info' | 'success' | 'error' } };

interface AndroidBridgeApi {
  getState(): string;
  requestPermissions(): void;
  openAppSettings(): void;
  openLocationSettings(): void;
  openWifiSettings(): void;
  setDeviceName(name: string): void;
  setVisible(visible: boolean): void;
  startDiscovery(): void;
  stopDiscovery(): void;
  connectPeer(peerId: string): void;
  disconnectPeer(): void;
  respondPairRequest(requestId: string, accept: boolean): void;
  startHotspot(): void;
  stopHotspot(): void;
  joinHotspotQr(qrPayload: string): void;
  pickAndSendFiles(): void;
  pickAndSendMedia(): void;
  pickAndSendFolder(): void;
  sendPendingSharedFiles(): void;
  sendText(text: string): void;
  respondTransfer(transferId: string, accept: boolean): void;
  pauseTransfer(transferId: string): void;
  resumeTransfer(transferId: string): void;
  cancelTransfer(transferId: string): void;
  clearCompletedTransfers(): void;
  openReceivedFile(uri: string, mimeType: string): void;
  shareReceivedFile(uri: string, mimeType: string): void;
  sendRoomSignal(envelopeJson: string): boolean;
  setThemeBars(bgHex: string, isDark: boolean): void;
  vibrate(kind: string): void;
}

declare global {
  interface Window {
    P2PNative?: AndroidBridgeApi;
    __p2pNativeEvent?: (rawJson: string) => void;
  }
}

export function isNativeAndroid(): boolean {
  return typeof window !== 'undefined' && Boolean(window.P2PNative);
}

export function getInitialNearbyState(): NearbyStateSnapshot {
  if (isNativeAndroid()) {
    try {
      const parsed = JSON.parse(window.P2PNative!.getState()) as NearbyStateSnapshot;
      if (parsed && typeof parsed === 'object') return parsed;
    } catch {
      // Fall through to default snapshot
    }
  }
  return {
    available: false,
    deviceName: '',
    visible: false,
    scanning: false,
    wifiEnabled: true,
    transport: null,
    connectedPeer: null,
    peers: [],
    transfers: [],
    hotspot: null,
    permissions: {
      granted: false,
      missing: [],
      needsLocationToggle: false,
      androidSdk: 0,
    },
    pendingShareCount: 0,
  };
}

type EventListener = (event: NativeBridgeEvent) => void;

const listeners = new Set<EventListener>();
let globalHandlerBound = false;

function ensureGlobalHandler(): void {
  if (globalHandlerBound || typeof window === 'undefined') return;
  globalHandlerBound = true;
  window.__p2pNativeEvent = (rawJson: string) => {
    try {
      const event = JSON.parse(rawJson) as NativeBridgeEvent;
      if (!event || typeof event.type !== 'string') return;
      listeners.forEach((listener) => {
        try {
          listener(event);
        } catch {
          // Isolate listener errors
        }
      });
    } catch {
      // Ignore malformed bridge events
    }
  };
}

export function subscribeNativeEvents(listener: EventListener): () => void {
  ensureGlobalHandler();
  listeners.add(listener);
  return () => {
    listeners.delete(listener);
  };
}

export const nativeBridge = {
  getState: (): NearbyStateSnapshot => getInitialNearbyState(),
  requestPermissions: () => window.P2PNative?.requestPermissions(),
  openAppSettings: () => window.P2PNative?.openAppSettings(),
  openLocationSettings: () => window.P2PNative?.openLocationSettings(),
  openWifiSettings: () => window.P2PNative?.openWifiSettings(),
  setDeviceName: (name: string) => window.P2PNative?.setDeviceName(name),
  setVisible: (visible: boolean) => window.P2PNative?.setVisible(visible),
  startDiscovery: () => window.P2PNative?.startDiscovery(),
  stopDiscovery: () => window.P2PNative?.stopDiscovery(),
  connectPeer: (peerId: string) => window.P2PNative?.connectPeer(peerId),
  disconnectPeer: () => window.P2PNative?.disconnectPeer(),
  respondPairRequest: (requestId: string, accept: boolean) =>
    window.P2PNative?.respondPairRequest(requestId, accept),
  startHotspot: () => window.P2PNative?.startHotspot(),
  stopHotspot: () => window.P2PNative?.stopHotspot(),
  joinHotspotQr: (qrPayload: string) => window.P2PNative?.joinHotspotQr(qrPayload),
  pickAndSendFiles: () => window.P2PNative?.pickAndSendFiles(),
  pickAndSendMedia: () => window.P2PNative?.pickAndSendMedia(),
  pickAndSendFolder: () => window.P2PNative?.pickAndSendFolder(),
  sendPendingSharedFiles: () => window.P2PNative?.sendPendingSharedFiles(),
  sendText: (text: string) => window.P2PNative?.sendText(text),
  respondTransfer: (transferId: string, accept: boolean) =>
    window.P2PNative?.respondTransfer(transferId, accept),
  pauseTransfer: (transferId: string) => window.P2PNative?.pauseTransfer(transferId),
  resumeTransfer: (transferId: string) => window.P2PNative?.resumeTransfer(transferId),
  cancelTransfer: (transferId: string) => window.P2PNative?.cancelTransfer(transferId),
  clearCompletedTransfers: () => window.P2PNative?.clearCompletedTransfers(),
  openReceivedFile: (uri: string, mimeType: string) =>
    window.P2PNative?.openReceivedFile(uri, mimeType),
  shareReceivedFile: (uri: string, mimeType: string) =>
    window.P2PNative?.shareReceivedFile(uri, mimeType),
  sendRoomSignal: (envelope: NearbyRoomSignalEnvelope): boolean => {
    if (!window.P2PNative) return false;
    try {
      return window.P2PNative.sendRoomSignal(JSON.stringify(envelope));
    } catch {
      return false;
    }
  },
  vibrate: (kind: 'light' | 'success' | 'error' = 'light') => window.P2PNative?.vibrate(kind),
};

export interface HotspotQrPayload {
  v: 1;
  ssid: string;
  pass: string;
  ip: string;
  cPort: number;
  dPort: number;
  tok: string;
  name: string;
}

export function parseHotspotQrPayload(raw: string): HotspotQrPayload | null {
  try {
    const trimmed = raw.trim();
    if (!trimmed.startsWith('P2PNEARBY:')) return null;
    const json = trimmed.slice('P2PNEARBY:'.length);
    const parsed = JSON.parse(json) as Partial<HotspotQrPayload>;
    if (
      parsed.v !== 1 ||
      typeof parsed.ssid !== 'string' ||
      !parsed.ssid ||
      typeof parsed.pass !== 'string' ||
      typeof parsed.ip !== 'string' ||
      typeof parsed.cPort !== 'number' ||
      typeof parsed.dPort !== 'number' ||
      typeof parsed.tok !== 'string'
    ) {
      return null;
    }
    return {
      v: 1,
      ssid: parsed.ssid,
      pass: parsed.pass,
      ip: parsed.ip,
      cPort: parsed.cPort,
      dPort: parsed.dPort,
      tok: parsed.tok,
      name: typeof parsed.name === 'string' && parsed.name ? parsed.name : 'Nearby Device',
    };
  } catch {
    return null;
  }
}

export function formatSpeed(bytesPerSec: number): string {
  if (!Number.isFinite(bytesPerSec) || bytesPerSec <= 0) return '0 B/s';
  if (bytesPerSec < 1024) return `${Math.round(bytesPerSec)} B/s`;
  if (bytesPerSec < 1024 * 1024) return `${(bytesPerSec / 1024).toFixed(0)} KB/s`;
  return `${(bytesPerSec / (1024 * 1024)).toFixed(1)} MB/s`;
}

export function formatEtaShort(seconds: number): string {
  if (!Number.isFinite(seconds) || seconds <= 0) return '';
  if (seconds < 60) return `${Math.ceil(seconds)}s left`;
  const m = Math.floor(seconds / 60);
  const s = Math.ceil(seconds % 60);
  if (m < 60) return s > 0 ? `${m}m ${s}s left` : `${m}m left`;
  const h = Math.floor(m / 60);
  return `${h}h ${m % 60}m left`;
}
