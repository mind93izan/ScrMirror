/**
 * KidWatch Relay Server — Deno Deploy Edition (Zero-dependency, Free Tier WebSocket + BroadcastChannel)
 *
 * Entrypoint for Deno Deploy (https://dash.deno.com):
 *   Repository : mind93izan/ScrMirror
 *   Entrypoint : deno-server/main.ts
 */

const FRAME_TYPE_JPEG = 0x00;
const FRAME_TYPE_H264_KEY = 0x01;
const FRAME_TYPE_H264_DELTA = 0x02;
const FRAME_TYPE_AUDIO_PCM = 0x03;

const MIME_TYPES: Record<string, string> = {
  "/": "text/html; charset=utf-8",
  "/index.html": "text/html; charset=utf-8",
  "/styles.css": "text/css; charset=utf-8",
  "/app.js": "application/javascript; charset=utf-8",
};

interface ViewerMeta {
  id: string;
  supportsH264: boolean;
  supportsE2ee: boolean;
}

interface DeviceSession {
  deviceId: string;
  pin: string;
  ws: WebSocket;
  channel: BroadcastChannel;
  deviceInfo: Record<string, unknown>;
  streamConfig: {
    codec: string;
    e2ee: boolean;
    fps: number;
    quality: number;
    maxWidth: number;
    bitrateKbps: number;
    audioEnabled: boolean;
    paused: boolean;
  };
  viewers: Map<string, ViewerMeta>;
  lastFrame: Uint8Array | null;
  lastFrameAt: number;
}

const localDevices = new Map<string, DeviceSession>();

function normalizeDeviceId(raw: unknown): string {
  return String(raw ?? "")
    .trim()
    .toUpperCase()
    .replace(/[^A-Z0-9]/g, "");
}

function clamp(num: unknown, min: number, max: number, fallback: number): number {
  const n = Number(num);
  if (!Number.isFinite(n)) return fallback;
  return Math.min(max, Math.max(min, Math.round(n)));
}

function sendJson(ws: WebSocket, payload: unknown) {
  if (ws.readyState === WebSocket.OPEN) {
    ws.send(JSON.stringify(payload));
  }
}

function syncStreamControl(session: DeviceSession, forceKeyframe = false) {
  const viewerCount = session.viewers.size;
  const shouldStream = viewerCount > 0 && !session.streamConfig.paused;

  let allH264 = true;
  let allE2ee = true;
  for (const v of session.viewers.values()) {
    if (!v.supportsH264) allH264 = false;
    if (!v.supportsE2ee) allE2ee = false;
  }

  session.streamConfig.codec = viewerCount === 0 ? "h264" : allH264 ? "h264" : "jpeg";
  session.streamConfig.e2ee = viewerCount === 0 ? false : allE2ee;

  sendJson(session.ws, {
    type: "stream_control",
    streaming: shouldStream,
    viewerCount,
    codec: session.streamConfig.codec,
    e2ee: session.streamConfig.e2ee,
    fps: session.streamConfig.fps,
    quality: session.streamConfig.quality,
    maxWidth: session.streamConfig.maxWidth,
    bitrateKbps: session.streamConfig.bitrateKbps,
    audioEnabled: Boolean(shouldStream && session.streamConfig.audioEnabled),
    requestKeyframe: Boolean(forceKeyframe && shouldStream),
  });
}

function handleDeviceRegistration(ws: WebSocket, msg: Record<string, unknown>): DeviceSession | null {
  const deviceId = normalizeDeviceId(msg.deviceId);
  const pin = String(msg.pin ?? "").trim();

  if (deviceId.length < 4 || deviceId.length > 12) {
    sendJson(ws, { type: "register_error", message: "Kode Perangkat harus 4-12 karakter." });
    return null;
  }
  if (pin.length < 4 || pin.length > 12) {
    sendJson(ws, { type: "register_error", message: "PIN harus minimal 4 karakter." });
    return null;
  }

  // Close old local session if reconnecting on same isolate
  const prev = localDevices.get(deviceId);
  if (prev && prev.ws !== ws) {
    try {
      prev.channel.close();
      prev.ws.close(4001, "Replaced");
    } catch {
      // ignore
    }
  }

  const width = clamp(msg.width, 100, 4320, 1080);
  const height = clamp(msg.height, 100, 4320, 2400);
  const channel = new BroadcastChannel(`kidwatch-room-${deviceId}`);

  const session: DeviceSession = {
    deviceId,
    pin,
    ws,
    channel,
    deviceInfo: {
      deviceName: String(msg.deviceName ?? "HP Anak").slice(0, 50),
      model: String(msg.model ?? "Android").slice(0, 60),
      androidVersion: String(msg.androidVersion ?? "-").slice(0, 20),
      battery: clamp(msg.battery, 0, 100, 100),
      charging: Boolean(msg.charging),
      screenOn: msg.screenOn !== false,
      width,
      height,
      orientation: width > height ? "landscape" : "portrait",
      currentApp: String(msg.currentApp ?? "").slice(0, 80),
      topApps: Array.isArray(msg.topApps) ? msg.topApps.slice(0, 8) : [],
      restLocked: Boolean(msg.restLocked),
    },
    streamConfig: {
      codec: "h264",
      e2ee: false,
      fps: 24,
      quality: 60,
      maxWidth: 540,
      bitrateKbps: 900,
      audioEnabled: false,
      paused: false,
    },
    viewers: new Map(),
    lastFrame: null,
    lastFrameAt: 0,
  };

  channel.onmessage = (ev) => {
    const data = ev.data;
    if (!data || typeof data !== "object") return;

    switch (data.kind) {
      case "viewer_join_req": {
        if (String(data.pin ?? "").trim() !== session.pin) {
          channel.postMessage({
            kind: "viewer_join_err",
            viewerId: data.viewerId,
            code: "INVALID_PIN",
            message: "PIN salah. Periksa kembali PIN pada perangkat target.",
          });
          return;
        }
        session.viewers.set(data.viewerId, {
          id: data.viewerId,
          supportsH264: Boolean(data.supportsH264),
          supportsE2ee: Boolean(data.supportsE2ee),
        });
        syncStreamControl(session, true);
        channel.postMessage({
          kind: "viewer_join_ok",
          viewerId: data.viewerId,
          deviceId: session.deviceId,
          online: session.ws.readyState === WebSocket.OPEN,
          deviceInfo: session.deviceInfo,
          streamConfig: session.streamConfig,
          viewerCount: session.viewers.size,
        });
        if (session.lastFrame && Date.now() - session.lastFrameAt < 15_000) {
          channel.postMessage({ kind: "frame", bytes: session.lastFrame });
        }
        break;
      }

      case "viewer_leave": {
        if (session.viewers.delete(data.viewerId)) {
          syncStreamControl(session, false);
        }
        break;
      }

      case "viewer_update_cfg": {
        if (!session.viewers.has(data.viewerId)) return;
        const patch = data.patch ?? {};
        if (patch.fps !== undefined) session.streamConfig.fps = clamp(patch.fps, 2, 30, session.streamConfig.fps);
        if (patch.quality !== undefined) session.streamConfig.quality = clamp(patch.quality, 20, 85, session.streamConfig.quality);
        if (patch.maxWidth !== undefined) session.streamConfig.maxWidth = clamp(patch.maxWidth, 320, 1080, session.streamConfig.maxWidth);
        if (patch.bitrateKbps !== undefined) session.streamConfig.bitrateKbps = clamp(patch.bitrateKbps, 250, 4000, session.streamConfig.bitrateKbps);
        if (patch.paused !== undefined) session.streamConfig.paused = Boolean(patch.paused);
        if (patch.audioEnabled !== undefined) session.streamConfig.audioEnabled = Boolean(patch.audioEnabled);

        syncStreamControl(session, true);
        channel.postMessage({
          kind: "cfg_updated",
          streamConfig: session.streamConfig,
        });
        break;
      }

      case "viewer_req_keyframe": {
        if (session.viewers.has(data.viewerId)) {
          syncStreamControl(session, true);
        }
        break;
      }

      case "viewer_command": {
        if (!session.viewers.has(data.viewerId)) return;
        const cmd = data.cmd ?? {};
        if (cmd.command === "notify") {
          sendJson(session.ws, {
            type: "parent_command",
            command: "notify",
            message: String(cmd.message ?? "Orang tua memanggilmu!").slice(0, 200),
          });
        } else if (cmd.command === "lock_rest") {
          const enabled = Boolean(cmd.enabled);
          const durationMin = clamp(cmd.durationMin, 0, 480, 0);
          if (durationMin === 0) {
            session.deviceInfo.restLocked = enabled;
          }
          sendJson(session.ws, {
            type: "parent_command",
            command: "lock_rest",
            enabled,
            message: String(cmd.message ?? "Waktunya istirahat dulu ya!").slice(0, 200),
            durationMin,
          });
          channel.postMessage({
            kind: "device_status",
            online: true,
            deviceInfo: session.deviceInfo,
            viewerCount: session.viewers.size,
          });
        } else if (cmd.command === "pointer") {
          sendJson(session.ws, {
            type: "parent_command",
            command: "pointer",
            x: Math.min(1, Math.max(0, Number(cmd.x) || 0.5)),
            y: Math.min(1, Math.max(0, Number(cmd.y) || 0.5)),
          });
        }
        break;
      }
    }
  };

  localDevices.set(deviceId, session);

  sendJson(ws, {
    type: "registered",
    deviceId,
    viewerCount: 0,
    streamConfig: session.streamConfig,
  });
  syncStreamControl(session, false);

  // Notify any waiting viewers on the same room channel that device is back online
  channel.postMessage({
    kind: "device_status",
    online: true,
    deviceInfo: session.deviceInfo,
    viewerCount: session.viewers.size,
  });

  return session;
}

function handleWebSocket(req: Request): Response {
  const { socket, response } = Deno.upgradeWebSocket(req);

  let role: "device" | "viewer" | null = null;
  let deviceSession: DeviceSession | null = null;

  // Viewer-side state
  const viewerId = crypto.randomUUID();
  let viewerChannel: BroadcastChannel | null = null;
  let viewerAuthenticated = false;
  let viewerJoinTimeout: number | null = null;

  function cleanupViewer() {
    if (viewerJoinTimeout !== null) {
      clearTimeout(viewerJoinTimeout);
      viewerJoinTimeout = null;
    }
    if (viewerChannel) {
      try {
        if (viewerAuthenticated) {
          viewerChannel.postMessage({ kind: "viewer_leave", viewerId });
        }
        viewerChannel.close();
      } catch {
        // ignore
      }
      viewerChannel = null;
    }
    viewerAuthenticated = false;
  }

  socket.onmessage = (event) => {
    // Binary packet from Android device
    if (event.data instanceof ArrayBuffer || event.data instanceof Uint8Array) {
      if (role !== "device" || !deviceSession) return;
      const bytes = event.data instanceof Uint8Array ? event.data : new Uint8Array(event.data);
      if (bytes.length < 2) return;

      const baseType = bytes[0] & 0x7f;
      if (baseType === FRAME_TYPE_H264_KEY || baseType === FRAME_TYPE_JPEG) {
        deviceSession.lastFrame = bytes;
        deviceSession.lastFrameAt = Date.now();
      }
      deviceSession.channel.postMessage({ kind: "frame", bytes });
      return;
    }

    if (typeof event.data !== "string") return;

    let msg: Record<string, unknown>;
    try {
      msg = JSON.parse(event.data);
    } catch {
      return;
    }

    switch (msg.type) {
      case "ping": {
        sendJson(socket, { type: "pong", ts: msg.ts ?? Date.now() });
        break;
      }

      case "register_device": {
        const session = handleDeviceRegistration(socket, msg);
        if (session) {
          role = "device";
          deviceSession = session;
        }
        break;
      }

      case "device_telemetry": {
        if (role !== "device" || !deviceSession) return;
        const info = deviceSession.deviceInfo;
        if (msg.battery !== undefined) info.battery = clamp(msg.battery, 0, 100, Number(info.battery ?? 100));
        if (msg.charging !== undefined) info.charging = Boolean(msg.charging);
        if (msg.screenOn !== undefined) info.screenOn = Boolean(msg.screenOn);
        if (msg.width !== undefined && msg.height !== undefined) {
          const w = clamp(msg.width, 100, 4320, 1080);
          const h = clamp(msg.height, 100, 4320, 2400);
          info.width = w;
          info.height = h;
          info.orientation = w > h ? "landscape" : "portrait";
        }
        if (msg.currentApp !== undefined) info.currentApp = String(msg.currentApp ?? "").slice(0, 80);
        if (Array.isArray(msg.topApps)) info.topApps = msg.topApps.slice(0, 8);
        if (msg.restLocked !== undefined) info.restLocked = Boolean(msg.restLocked);

        deviceSession.channel.postMessage({
          kind: "device_status",
          online: true,
          deviceInfo: info,
          viewerCount: deviceSession.viewers.size,
        });
        break;
      }

      case "child_ack": {
        if (role !== "device" || !deviceSession) return;
        if (msg.restLocked !== undefined) {
          deviceSession.deviceInfo.restLocked = Boolean(msg.restLocked);
        }
        deviceSession.channel.postMessage({
          kind: "child_ack",
          event: String(msg.event ?? "").slice(0, 40),
          message: String(msg.message ?? "").slice(0, 160),
          restLocked: Boolean(deviceSession.deviceInfo.restLocked),
        });
        break;
      }

      case "join_viewer": {
        cleanupViewer();
        const deviceId = normalizeDeviceId(msg.deviceId);
        const pin = String(msg.pin ?? "").trim();

        if (deviceId.length < 4 || pin.length < 4) {
          sendJson(socket, {
            type: "join_error",
            code: "INVALID_INPUT",
            message: "Kode Perangkat & PIN minimal 4 karakter.",
          });
          return;
        }

        role = "viewer";
        const ch = new BroadcastChannel(`kidwatch-room-${deviceId}`);
        viewerChannel = ch;

        ch.onmessage = (ev) => {
          const d = ev.data;
          if (!d || typeof d !== "object") return;

          if (d.kind === "viewer_join_err" && d.viewerId === viewerId) {
            cleanupViewer();
            sendJson(socket, {
              type: "join_error",
              code: d.code ?? "INVALID_PIN",
              message: d.message ?? "Gagal masuk.",
            });
            return;
          }

          if (d.kind === "viewer_join_ok" && d.viewerId === viewerId) {
            if (viewerJoinTimeout !== null) {
              clearTimeout(viewerJoinTimeout);
              viewerJoinTimeout = null;
            }
            viewerAuthenticated = true;
            sendJson(socket, {
              type: "joined",
              deviceId: d.deviceId,
              online: d.online,
              deviceInfo: d.deviceInfo,
              streamConfig: d.streamConfig,
              viewerCount: d.viewerCount,
            });
            return;
          }

          if (!viewerAuthenticated) return;

          if (d.kind === "frame" && d.bytes instanceof Uint8Array) {
            if (socket.readyState === WebSocket.OPEN && socket.bufferedAmount < 1024 * 1024) {
              socket.send(d.bytes);
            }
          } else if (d.kind === "device_status") {
            sendJson(socket, {
              type: "device_status",
              online: d.online,
              deviceInfo: d.deviceInfo,
              viewerCount: d.viewerCount,
            });
          } else if (d.kind === "cfg_updated") {
            sendJson(socket, {
              type: "stream_config_updated",
              streamConfig: d.streamConfig,
            });
          } else if (d.kind === "child_ack") {
            sendJson(socket, {
              type: "child_ack",
              event: d.event,
              message: d.message,
              restLocked: d.restLocked,
            });
          }
        };

        // Request device isolate (same or remote edge region) to authenticate this viewer
        ch.postMessage({
          kind: "viewer_join_req",
          viewerId,
          pin,
          supportsH264: Boolean(msg.supportsH264),
          supportsE2ee: Boolean(msg.supportsE2ee),
        });

        // Wait up to 3.5 seconds for device isolate response
        viewerJoinTimeout = setTimeout(() => {
          if (!viewerAuthenticated) {
            cleanupViewer();
            sendJson(socket, {
              type: "join_error",
              code: "DEVICE_OFFLINE",
              message:
                'Perangkat dengan kode tersebut belum aktif. Pastikan tombol "Mulai Bagikan Layar" sudah dinyalakan.',
            });
          }
        }, 3500);
        break;
      }

      case "update_stream_config": {
        if (role !== "viewer" || !viewerAuthenticated || !viewerChannel) return;
        viewerChannel.postMessage({ kind: "viewer_update_cfg", viewerId, patch: msg });
        break;
      }

      case "request_keyframe": {
        if (role !== "viewer" || !viewerAuthenticated || !viewerChannel) return;
        viewerChannel.postMessage({ kind: "viewer_req_keyframe", viewerId });
        break;
      }

      case "parent_command": {
        if (role !== "viewer" || !viewerAuthenticated || !viewerChannel) return;
        viewerChannel.postMessage({ kind: "viewer_command", viewerId, cmd: msg });
        break;
      }
    }
  };

  socket.onclose = () => {
    if (role === "device" && deviceSession) {
      const s = deviceSession;
      if (localDevices.get(s.deviceId) === s) {
        localDevices.delete(s.deviceId);
      }
      try {
        s.channel.postMessage({
          kind: "device_status",
          online: false,
          deviceInfo: s.deviceInfo,
          viewerCount: s.viewers.size,
        });
        s.channel.close();
      } catch {
        // ignore
      }
      deviceSession = null;
    } else if (role === "viewer") {
      cleanupViewer();
    }
  };

  return response;
}

Deno.serve(async (req: Request) => {
  const url = new URL(req.url);

  if (url.pathname === "/health") {
    return Response.json({
      status: "ok",
      runtime: "deno-deploy",
      activeLocalDevices: localDevices.size,
      timestamp: Date.now(),
    });
  }

  if (url.pathname === "/ws") {
    if (req.headers.get("upgrade")?.toLowerCase() !== "websocket") {
      return new Response("Expected WebSocket upgrade", { status: 426 });
    }
    return handleWebSocket(req);
  }

  // Serve static Web Dashboard files from ../server/public
  const filePath = url.pathname === "/" ? "/index.html" : url.pathname;
  const contentType = MIME_TYPES[filePath];
  if (contentType) {
    try {
      const fileUrl = new URL(`../server/public${filePath}`, import.meta.url);
      const data = await Deno.readFile(fileUrl);
      return new Response(data, {
        status: 200,
        headers: { "content-type": contentType },
      });
    } catch {
      return new Response("File not found", { status: 404 });
    }
  }

  return new Response("Not Found", { status: 404 });
});
