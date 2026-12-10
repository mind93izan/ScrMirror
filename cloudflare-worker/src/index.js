import { DurableObject } from "cloudflare:workers";

const FRAME_TYPE_JPEG = 0x00;
const FRAME_TYPE_H264_KEY = 0x01;
const FRAME_TYPE_H264_DELTA = 0x02;
const FRAME_TYPE_AUDIO_PCM = 0x03;

function normalizeDeviceId(raw) {
  return String(raw || "")
    .trim()
    .toUpperCase()
    .replace(/[^A-Z0-9]/g, "");
}

function clamp(num, min, max, fallback) {
  const n = Number(num);
  if (!Number.isFinite(n)) return fallback;
  return Math.min(max, Math.max(min, Math.round(n)));
}

function sendJson(ws, payload) {
  try {
    ws.send(JSON.stringify(payload));
  } catch {
    // ignore closed socket
  }
}

export class RoomRelay extends DurableObject {
  constructor(ctx, env) {
    super(ctx, env);
    this.rooms = new Map();
    this.meta = new Map(); // WebSocket -> { role, deviceId, supportsH264, supportsE2ee, needsKeyframe }
  }

  async fetch(request) {
    const url = new URL(request.url);
    if (url.pathname === "/health") {
      return Response.json({
        status: "ok",
        runtime: "cloudflare-workers-do",
        activeRooms: this.rooms.size,
        timestamp: Date.now(),
      });
    }

    if (url.pathname === "/status") {
      const rawIds = url.searchParams.get("ids") || "";
      const ids = rawIds
        .split(",")
        .map((s) => normalizeDeviceId(s))
        .filter((s) => s.length >= 4)
        .slice(0, 12);
      const statuses = {};
      for (const id of ids) {
        const room = this.rooms.get(id);
        const online = Boolean(room && room.deviceWs);
        statuses[id] = {
          online,
          deviceName: room?.deviceInfo?.deviceName || "",
          battery: room?.deviceInfo?.battery ?? -1,
          charging: Boolean(room?.deviceInfo?.charging),
          screenOn: room?.deviceInfo?.screenOn !== false,
        };
      }
      return Response.json({ statuses, timestamp: Date.now() });
    }

    if (request.headers.get("Upgrade")?.toLowerCase() !== "websocket") {
      return new Response("Expected WebSocket upgrade", { status: 426 });
    }

    const pair = new WebSocketPair();
    const client = pair[0];
    const server = pair[1];
    server.accept();

    this.meta.set(server, {
      role: null,
      deviceId: null,
      supportsH264: true,
      supportsE2ee: false,
      needsKeyframe: false,
    });

    server.addEventListener("message", (event) => {
      this.onMessage(server, event.data);
    });

    server.addEventListener("close", () => {
      this.onClose(server);
    });

    server.addEventListener("error", () => {
      this.onClose(server);
    });

    return new Response(null, { status: 101, webSocket: client });
  }

  resolveRoomCodec(room) {
    if (room.viewers.size === 0) return "h264";
    for (const v of room.viewers) {
      const m = this.meta.get(v);
      if (m && !m.supportsH264) return "jpeg";
    }
    return "h264";
  }

  resolveRoomE2ee(room) {
    if (room.viewers.size === 0) return false;
    for (const v of room.viewers) {
      const m = this.meta.get(v);
      if (m && !m.supportsE2ee) return false;
    }
    return true;
  }

  broadcastToViewers(room, payload) {
    const serialized = JSON.stringify(payload);
    for (const viewer of room.viewers) {
      try {
        viewer.send(serialized);
      } catch {
        // ignore
      }
    }
  }

  syncStreamControl(room, forceKeyframe = false) {
    if (!room.deviceWs) return;
    const viewerCount = room.viewers.size;
    const shouldStream = viewerCount > 0 && !room.streamConfig.paused;
    const shouldAudio = viewerCount > 0 && Boolean(room.streamConfig.audioEnabled);
    room.streamConfig.codec = this.resolveRoomCodec(room);
    room.streamConfig.e2ee = this.resolveRoomE2ee(room);

    sendJson(room.deviceWs, {
      type: "stream_control",
      streaming: shouldStream,
      viewerCount,
      codec: room.streamConfig.codec,
      e2ee: room.streamConfig.e2ee,
      fps: room.streamConfig.fps,
      quality: room.streamConfig.quality,
      maxWidth: room.streamConfig.maxWidth,
      bitrateKbps: room.streamConfig.bitrateKbps,
      audioEnabled: shouldAudio,
      requestKeyframe: Boolean(forceKeyframe && shouldStream),
    });
  }

  onMessage(ws, data) {
    const info = this.meta.get(ws);
    if (!info) return;

    // Binary video/audio frame from Android device
    if (data instanceof ArrayBuffer || ArrayBuffer.isView(data)) {
      if (info.role !== "device" || !info.deviceId) return;
      const room = this.rooms.get(info.deviceId);
      if (!room || room.deviceWs !== ws) return;

      const bytes = data instanceof ArrayBuffer ? new Uint8Array(data) : new Uint8Array(data.buffer, data.byteOffset, data.byteLength);
      if (bytes.length < 2) return;

      const baseType = bytes[0] & 0x7f;
      if (baseType === FRAME_TYPE_H264_KEY || baseType === FRAME_TYPE_JPEG) {
        room.lastFrame = bytes;
        room.lastFrameAt = Date.now();
      }

      for (const viewer of room.viewers) {
        const vm = this.meta.get(viewer);
        if (baseType === FRAME_TYPE_H264_DELTA && vm?.needsKeyframe) continue;
        if (baseType === FRAME_TYPE_H264_KEY && vm) vm.needsKeyframe = false;
        try {
          viewer.send(bytes);
        } catch {
          // ignore
        }
      }
      return;
    }

    if (typeof data !== "string") return;

    let msg;
    try {
      msg = JSON.parse(data);
    } catch {
      return;
    }

    switch (msg.type) {
      case "ping": {
        sendJson(ws, { type: "pong", ts: msg.ts || Date.now() });
        break;
      }

      case "register_device": {
        const deviceId = normalizeDeviceId(msg.deviceId);
        const pin = String(msg.pin || "").trim();
        if (deviceId.length < 4 || deviceId.length > 12) {
          sendJson(ws, { type: "register_error", message: "Kode Perangkat harus 4-12 karakter." });
          return;
        }
        if (pin.length < 4 || pin.length > 12) {
          sendJson(ws, { type: "register_error", message: "PIN harus minimal 4 karakter." });
          return;
        }

        let room = this.rooms.get(deviceId);
        if (room && room.deviceWs && room.deviceWs !== ws) {
          try {
            const oldMeta = this.meta.get(room.deviceWs);
            if (oldMeta) oldMeta.role = null;
            room.deviceWs.close(4001, "Replaced");
          } catch {
            // ignore
          }
        }

        const w = clamp(msg.width, 100, 4320, 1080);
        const h = clamp(msg.height, 100, 4320, 2400);
        const deviceInfo = {
          deviceName: String(msg.deviceName || "HP Anak").slice(0, 50),
          model: String(msg.model || "Android").slice(0, 60),
          androidVersion: String(msg.androidVersion || "-").slice(0, 20),
          battery: clamp(msg.battery, 0, 100, 100),
          charging: Boolean(msg.charging),
          screenOn: msg.screenOn !== false,
          width: w,
          height: h,
          orientation: w > h ? "landscape" : "portrait",
          currentApp: String(msg.currentApp || "").slice(0, 80),
          topApps: Array.isArray(msg.topApps) ? msg.topApps.slice(0, 8) : [],
          restLocked: Boolean(msg.restLocked),
        };

        if (!room) {
          room = {
            deviceId,
            pin,
            deviceWs: ws,
            deviceInfo,
            viewers: new Set(),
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
            lastFrame: null,
            lastFrameAt: 0,
          };
          this.rooms.set(deviceId, room);
        } else {
          const pinChanged = room.pin !== pin;
          room.pin = pin;
          room.deviceWs = ws;
          room.deviceInfo = deviceInfo;
          if (pinChanged && room.viewers.size > 0) {
            this.broadcastToViewers(room, {
              type: "force_disconnect",
              message: "PIN perangkat diperbarui. Silakan masuk kembali.",
            });
            for (const v of room.viewers) {
              try {
                v.close(4003, "PIN updated");
              } catch {
                // ignore
              }
            }
            room.viewers.clear();
          }
        }

        info.role = "device";
        info.deviceId = deviceId;

        sendJson(ws, {
          type: "registered",
          deviceId,
          viewerCount: room.viewers.size,
          streamConfig: room.streamConfig,
        });

        this.broadcastToViewers(room, {
          type: "device_status",
          online: true,
          deviceInfo: room.deviceInfo,
          viewerCount: room.viewers.size,
        });

        this.syncStreamControl(room, true);
        break;
      }

      case "device_telemetry": {
        if (info.role !== "device" || !info.deviceId) return;
        const room = this.rooms.get(info.deviceId);
        if (!room || room.deviceWs !== ws) return;

        if (msg.battery !== undefined) room.deviceInfo.battery = clamp(msg.battery, 0, 100, room.deviceInfo.battery);
        if (msg.charging !== undefined) room.deviceInfo.charging = Boolean(msg.charging);
        if (msg.screenOn !== undefined) room.deviceInfo.screenOn = Boolean(msg.screenOn);
        if (msg.width !== undefined && msg.height !== undefined) {
          room.deviceInfo.width = clamp(msg.width, 100, 4320, room.deviceInfo.width);
          room.deviceInfo.height = clamp(msg.height, 100, 4320, room.deviceInfo.height);
          room.deviceInfo.orientation = room.deviceInfo.width > room.deviceInfo.height ? "landscape" : "portrait";
        }
        if (msg.currentApp !== undefined) room.deviceInfo.currentApp = String(msg.currentApp || "").slice(0, 80);
        if (Array.isArray(msg.topApps)) room.deviceInfo.topApps = msg.topApps.slice(0, 8);
        if (msg.restLocked !== undefined) room.deviceInfo.restLocked = Boolean(msg.restLocked);

        this.broadcastToViewers(room, {
          type: "device_status",
          online: true,
          deviceInfo: room.deviceInfo,
          viewerCount: room.viewers.size,
        });
        break;
      }

      case "child_ack": {
        if (info.role !== "device" || !info.deviceId) return;
        const room = this.rooms.get(info.deviceId);
        if (!room || room.deviceWs !== ws) return;

        if (msg.restLocked !== undefined) room.deviceInfo.restLocked = Boolean(msg.restLocked);
        this.broadcastToViewers(room, {
          type: "child_ack",
          event: String(msg.event || "").slice(0, 40),
          message: String(msg.message || "").slice(0, 160),
          restLocked: room.deviceInfo.restLocked,
          ts: Date.now(),
        });
        break;
      }

      case "join_viewer": {
        const deviceId = normalizeDeviceId(msg.deviceId);
        const pin = String(msg.pin || "").trim();
        const room = this.rooms.get(deviceId);

        if (!room) {
          sendJson(ws, {
            type: "join_error",
            code: "DEVICE_OFFLINE",
            message: 'Perangkat dengan kode tersebut belum aktif. Pastikan tombol "Mulai Bagikan Layar" sudah dinyalakan.',
          });
          return;
        }
        if (room.pin !== pin) {
          sendJson(ws, {
            type: "join_error",
            code: "INVALID_PIN",
            message: "PIN salah. Periksa kembali PIN pada perangkat target.",
          });
          return;
        }

        if (info.role === "viewer" && info.deviceId && this.rooms.has(info.deviceId)) {
          const prev = this.rooms.get(info.deviceId);
          prev.viewers.delete(ws);
          this.syncStreamControl(prev, false);
        }

        info.role = "viewer";
        info.deviceId = deviceId;
        info.supportsH264 = Boolean(msg.supportsH264);
        info.supportsE2ee = Boolean(msg.supportsE2ee);
        info.needsKeyframe = info.supportsH264;
        room.viewers.add(ws);

        room.streamConfig.codec = this.resolveRoomCodec(room);
        room.streamConfig.e2ee = this.resolveRoomE2ee(room);

        sendJson(ws, {
          type: "joined",
          deviceId,
          online: Boolean(room.deviceWs),
          deviceInfo: room.deviceInfo,
          streamConfig: room.streamConfig,
          viewerCount: room.viewers.size,
        });

        if (room.lastFrame && Date.now() - room.lastFrameAt < 15_000) {
          const hdr = room.lastFrame[0];
          const base = hdr & 0x7f;
          const isE2ee = (hdr & 0x80) !== 0;
          const compatible =
            isE2ee === room.streamConfig.e2ee &&
            ((room.streamConfig.codec === "h264" && base === FRAME_TYPE_H264_KEY) ||
              (room.streamConfig.codec === "jpeg" && base === FRAME_TYPE_JPEG));
          if (compatible) {
            info.needsKeyframe = false;
            try {
              ws.send(room.lastFrame);
            } catch {
              // ignore
            }
          }
        }

        this.broadcastToViewers(room, { type: "viewer_count", viewerCount: room.viewers.size });
        this.syncStreamControl(room, true);
        break;
      }

      case "update_stream_config": {
        if (info.role !== "viewer" || !info.deviceId) return;
        const room = this.rooms.get(info.deviceId);
        if (!room || !room.viewers.has(ws)) return;

        if (msg.fps !== undefined) room.streamConfig.fps = clamp(msg.fps, 2, 30, room.streamConfig.fps);
        if (msg.quality !== undefined) room.streamConfig.quality = clamp(msg.quality, 20, 85, room.streamConfig.quality);
        if (msg.maxWidth !== undefined) room.streamConfig.maxWidth = clamp(msg.maxWidth, 320, 1080, room.streamConfig.maxWidth);
        if (msg.bitrateKbps !== undefined) room.streamConfig.bitrateKbps = clamp(msg.bitrateKbps, 250, 4000, room.streamConfig.bitrateKbps);
        if (msg.paused !== undefined) room.streamConfig.paused = Boolean(msg.paused);
        if (msg.audioEnabled !== undefined) room.streamConfig.audioEnabled = Boolean(msg.audioEnabled);

        this.broadcastToViewers(room, { type: "stream_config_updated", streamConfig: room.streamConfig });
        this.syncStreamControl(room, true);
        break;
      }

      case "request_keyframe": {
        if (info.role !== "viewer" || !info.deviceId) return;
        const room = this.rooms.get(info.deviceId);
        if (!room || !room.viewers.has(ws)) return;
        info.needsKeyframe = true;
        this.syncStreamControl(room, true);
        break;
      }

      case "parent_command": {
        if (info.role !== "viewer" || !info.deviceId) return;
        const room = this.rooms.get(info.deviceId);
        if (!room || !room.viewers.has(ws)) return;
        if (!room.deviceWs) {
          sendJson(ws, { type: "command_error", message: "Perangkat target sedang offline." });
          return;
        }

        const cmd = String(msg.command || "");
        if (cmd === "notify") {
          sendJson(room.deviceWs, {
            type: "parent_command",
            command: "notify",
            message: String(msg.message || "Orang tua memanggilmu!").slice(0, 200),
          });
        } else if (cmd === "lock_rest") {
          const enabled = Boolean(msg.enabled);
          const durationMin = clamp(msg.durationMin, 0, 480, 0);
          if (durationMin === 0) room.deviceInfo.restLocked = enabled;
          sendJson(room.deviceWs, {
            type: "parent_command",
            command: "lock_rest",
            enabled,
            message: String(msg.message || "Waktunya istirahat dulu ya!").slice(0, 200),
            durationMin,
          });
          this.broadcastToViewers(room, {
            type: "device_status",
            online: true,
            deviceInfo: room.deviceInfo,
            viewerCount: room.viewers.size,
          });
        } else if (cmd === "pointer") {
          sendJson(room.deviceWs, {
            type: "parent_command",
            command: "pointer",
            x: Math.min(1, Math.max(0, Number(msg.x) || 0.5)),
            y: Math.min(1, Math.max(0, Number(msg.y) || 0.5)),
          });
        }
        break;
      }
    }
  }

  onClose(ws) {
    const info = this.meta.get(ws);
    this.meta.delete(ws);
    if (!info || !info.deviceId) return;
    const room = this.rooms.get(info.deviceId);
    if (!room) return;

    if (info.role === "device" && room.deviceWs === ws) {
      room.deviceWs = null;
      this.broadcastToViewers(room, {
        type: "device_status",
        online: false,
        deviceInfo: room.deviceInfo,
        viewerCount: room.viewers.size,
      });
    } else if (info.role === "viewer") {
      room.viewers.delete(ws);
      this.broadcastToViewers(room, { type: "viewer_count", viewerCount: room.viewers.size });
      this.syncStreamControl(room, false);
    }
  }
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    if (url.pathname === "/ws" || url.pathname === "/health" || url.pathname === "/status") {
      const id = env.ROOM_RELAY.idFromName("global-hub");
      const stub = env.ROOM_RELAY.get(id);
      return stub.fetch(request);
    }
    return env.ASSETS.fetch(request);
  },
};
