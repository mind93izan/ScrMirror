const http = require('http');
const path = require('path');
const crypto = require('crypto');
const express = require('express');
const { WebSocketServer, WebSocket } = require('ws');

const PORT = Number(process.env.PORT || 3000);
const HOST = process.env.HOST || '0.0.0.0';

const app = express();
app.disable('x-powered-by');
app.use(express.json());
app.use(express.static(path.join(__dirname, '..', 'public')));

// Health check endpoint for cloud platforms (Render, Railway, Fly.io, Docker)
app.get('/health', (_req, res) => {
  res.json({
    status: 'ok',
    uptimeSec: Math.floor(process.uptime()),
    activeRooms: rooms.size,
    timestamp: Date.now()
  });
});

// Multi-device quick status endpoint (online/battery summary for saved devices)
app.get('/status', (req, res) => {
  const rawIds = String(req.query.ids || '');
  const ids = rawIds
    .split(',')
    .map((s) => normalizeDeviceId(s))
    .filter((s) => s.length >= 4)
    .slice(0, 12);
  const statuses = {};
  for (const id of ids) {
    const room = rooms.get(id);
    const online = Boolean(room && room.deviceWs && room.deviceWs.readyState === WebSocket.OPEN);
    statuses[id] = {
      online,
      deviceName: room?.deviceInfo?.deviceName || '',
      battery: room?.deviceInfo?.battery ?? -1,
      charging: Boolean(room?.deviceInfo?.charging),
      screenOn: room?.deviceInfo?.screenOn !== false
    };
  }
  res.json({ statuses, timestamp: Date.now() });
});

const server = http.createServer(app);
const wss = new WebSocketServer({
  server,
  path: '/ws',
  maxPayload: 4 * 1024 * 1024 // 4 MB max frame size
});

/**
 * Room registry keyed by normalized deviceId (6-12 chars).
 * Each room holds:
 * - deviceId: string
 * - pinSalt: string
 * - pinHash: Buffer
 * - deviceWs: WebSocket | null
 * - deviceInfo: object
 * - viewers: Set<WebSocket>
 * - streamConfig: { fps: number, quality: number, maxWidth: number, paused: boolean }
 * - lastFrame: Buffer | null
 * - lastFrameAt: number
 * - lastSeenAt: number
 */
const rooms = new Map();

/**
 * Simple brute-force limiter keyed by client IP.
 * { count: number, resetAt: number }
 */
const failedPinAttempts = new Map();
const MAX_PIN_ATTEMPTS = 5;
const PIN_WINDOW_MS = 60 * 1000;
const ROOM_TTL_MS = 60 * 60 * 1000; // Keep room metadata 1 hour after offline
const MAX_VIEWER_BUFFER_BYTES = 1024 * 1024; // 1 MB backpressure threshold

// Binary frame type header (byte 0)
const FRAME_TYPE_JPEG = 0x00;
const FRAME_TYPE_H264_KEY = 0x01;
const FRAME_TYPE_H264_DELTA = 0x02;
const FRAME_TYPE_AUDIO_PCM = 0x03;

function normalizeDeviceId(raw) {
  return String(raw || '')
    .trim()
    .toUpperCase()
    .replace(/[^A-Z0-9]/g, '');
}

function hashPin(pin, salt) {
  return crypto.scryptSync(String(pin), salt, 32);
}

function verifyPin(pin, salt, expectedHash) {
  const computed = hashPin(pin, salt);
  if (computed.length !== expectedHash.length) return false;
  return crypto.timingSafeEqual(computed, expectedHash);
}

function clamp(num, min, max, fallback) {
  const n = Number(num);
  if (!Number.isFinite(n)) return fallback;
  return Math.min(max, Math.max(min, Math.round(n)));
}

function getClientIp(req) {
  const forwarded = req.headers['x-forwarded-for'];
  if (typeof forwarded === 'string' && forwarded.length > 0) {
    return forwarded.split(',')[0].trim();
  }
  return req.socket.remoteAddress || 'unknown';
}

function checkRateLimit(ip) {
  const now = Date.now();
  const record = failedPinAttempts.get(ip);
  if (!record || now > record.resetAt) {
    return { allowed: true, remaining: MAX_PIN_ATTEMPTS };
  }
  if (record.count >= MAX_PIN_ATTEMPTS) {
    const retryAfterSec = Math.ceil((record.resetAt - now) / 1000);
    return { allowed: false, remaining: 0, retryAfterSec };
  }
  return { allowed: true, remaining: MAX_PIN_ATTEMPTS - record.count };
}

function recordFailedPin(ip) {
  const now = Date.now();
  const record = failedPinAttempts.get(ip);
  if (!record || now > record.resetAt) {
    failedPinAttempts.set(ip, { count: 1, resetAt: now + PIN_WINDOW_MS });
    return MAX_PIN_ATTEMPTS - 1;
  }
  record.count += 1;
  return Math.max(0, MAX_PIN_ATTEMPTS - record.count);
}

function clearFailedPin(ip) {
  failedPinAttempts.delete(ip);
}

function sendJson(ws, payload) {
  if (ws && ws.readyState === WebSocket.OPEN) {
    ws.send(JSON.stringify(payload));
  }
}

function broadcastToViewers(room, payload) {
  const serialized = JSON.stringify(payload);
  for (const viewer of room.viewers) {
    if (viewer.readyState === WebSocket.OPEN) {
      viewer.send(serialized);
    }
  }
}

function resolveRoomCodec(room) {
  if (room.viewers.size === 0) return room.streamConfig.codec || 'h264';
  // Use H.264 only when every active viewer supports WebCodecs H.264; else fallback to JPEG
  for (const viewer of room.viewers) {
    if (!viewer.supportsH264) {
      return 'jpeg';
    }
  }
  return 'h264';
}

function resolveRoomE2ee(room) {
  if (room.viewers.size === 0) return Boolean(room.streamConfig.e2ee);
  for (const viewer of room.viewers) {
    if (!viewer.supportsE2ee) {
      return false;
    }
  }
  return true;
}

function syncStreamControlToDevice(room, forceKeyframe = false) {
  if (!room.deviceWs || room.deviceWs.readyState !== WebSocket.OPEN) return;
  const activeViewers = room.viewers.size;
  const shouldStream = activeViewers > 0 && !room.streamConfig.paused;
  const shouldAudio = activeViewers > 0 && Boolean(room.streamConfig.audioEnabled);
  const activeCodec = resolveRoomCodec(room);
  const activeE2ee = resolveRoomE2ee(room);
  room.streamConfig.codec = activeCodec;
  room.streamConfig.e2ee = activeE2ee;

  sendJson(room.deviceWs, {
    type: 'stream_control',
    streaming: shouldStream,
    viewerCount: activeViewers,
    codec: activeCodec,
    e2ee: activeE2ee,
    fps: room.streamConfig.fps,
    quality: room.streamConfig.quality,
    maxWidth: room.streamConfig.maxWidth,
    bitrateKbps: room.streamConfig.bitrateKbps,
    audioEnabled: shouldAudio,
    requestKeyframe: Boolean(forceKeyframe && shouldStream)
  });
}

wss.on('connection', (ws, req) => {
  const clientIp = getClientIp(req);
  ws.isAlive = true;
  ws.role = null; // 'device' | 'viewer'
  ws.deviceId = null;

  ws.on('pong', () => {
    ws.isAlive = true;
  });

  ws.on('message', (data, isBinary) => {
    ws.isAlive = true;

    // Binary frame from Android device -> forward typed frame (0x00 JPEG, 0x01 H.264 Key, 0x02 H.264 Delta)
    if (isBinary) {
      if (ws.role !== 'device' || !ws.deviceId) return;
      const room = rooms.get(ws.deviceId);
      if (!room || room.deviceWs !== ws) return;

      const frameBuffer = Buffer.isBuffer(data) ? data : Buffer.from(data);
      if (frameBuffer.length < 2) return;

      const frameType = frameBuffer[0];
      // Mask out E2EE bit (0x80) so relay can route/cache keyframes without ever decrypting payload
      const baseType = frameType & 0x7f;
      room.lastSeenAt = Date.now();

      if (baseType === FRAME_TYPE_H264_KEY || baseType === FRAME_TYPE_JPEG) {
        room.lastFrame = frameBuffer;
        room.lastFrameAt = room.lastSeenAt;
      }

      for (const viewer of room.viewers) {
        if (viewer.readyState !== WebSocket.OPEN) continue;

        // Forward audio chunks only when buffer is healthy
        if (baseType === FRAME_TYPE_AUDIO_PCM) {
          if (viewer.bufferedAmount < MAX_VIEWER_BUFFER_BYTES / 2) {
            viewer.send(frameBuffer, { binary: true });
          }
          continue;
        }

        // Protect viewer memory; if congested on H.264, drop delta frames until next keyframe
        if (viewer.bufferedAmount >= MAX_VIEWER_BUFFER_BYTES) {
          if (baseType === FRAME_TYPE_H264_DELTA) {
            viewer.needsKeyframe = true;
          }
          continue;
        }

        if (baseType === FRAME_TYPE_H264_DELTA && viewer.needsKeyframe) {
          continue;
        }
        if (baseType === FRAME_TYPE_H264_KEY) {
          viewer.needsKeyframe = false;
        }

        viewer.send(frameBuffer, { binary: true });
      }
      return;
    }

    // JSON control message
    let msg;
    try {
      msg = JSON.parse(data.toString('utf8'));
    } catch {
      sendJson(ws, { type: 'error', message: 'Format pesan JSON tidak valid.' });
      return;
    }

    if (!msg || typeof msg.type !== 'string') return;

    switch (msg.type) {
      case 'ping': {
        sendJson(ws, { type: 'pong', ts: msg.ts || Date.now() });
        if (ws.deviceId && rooms.has(ws.deviceId)) {
          rooms.get(ws.deviceId).lastSeenAt = Date.now();
        }
        break;
      }

      case 'register_device': {
        const deviceId = normalizeDeviceId(msg.deviceId);
        const pin = String(msg.pin || '').trim();

        if (deviceId.length < 4 || deviceId.length > 12) {
          sendJson(ws, {
            type: 'register_error',
            message: 'Kode Perangkat harus 4-12 karakter huruf/angka.'
          });
          return;
        }
        if (pin.length < 4 || pin.length > 12) {
          sendJson(ws, {
            type: 'register_error',
            message: 'PIN harus minimal 4 karakter.'
          });
          return;
        }

        let room = rooms.get(deviceId);
        const pinSalt = crypto.randomBytes(16).toString('hex');
        const pinHash = hashPin(pin, pinSalt);

        // Replace previous stale socket for the same device if reconnecting
        if (room && room.deviceWs && room.deviceWs !== ws) {
          try {
            room.deviceWs.role = null;
            room.deviceWs.close(4001, 'Replaced by newer device session');
          } catch {
            // ignore
          }
        }

        const deviceInfo = {
          deviceName: String(msg.deviceName || 'HP Anak').slice(0, 50),
          model: String(msg.model || 'Android').slice(0, 60),
          androidVersion: String(msg.androidVersion || '-').slice(0, 20),
          battery: clamp(msg.battery, 0, 100, 100),
          charging: Boolean(msg.charging),
          screenOn: msg.screenOn !== false,
          width: clamp(msg.width, 100, 4320, 1080),
          height: clamp(msg.height, 100, 4320, 2400),
          orientation: msg.width > msg.height ? 'landscape' : 'portrait',
          currentApp: String(msg.currentApp || '').slice(0, 80),
          topApps: Array.isArray(msg.topApps) ? msg.topApps.slice(0, 8) : [],
          restLocked: Boolean(msg.restLocked)
        };

        if (!room) {
          room = {
            deviceId,
            pinSalt,
            pinHash,
            deviceWs: ws,
            deviceInfo,
            viewers: new Set(),
            streamConfig: {
              codec: 'h264',
              e2ee: false,
              fps: 24,
              quality: 60,
              maxWidth: 540,
              bitrateKbps: 900,
              audioEnabled: false,
              paused: false
            },
            lastFrame: null,
            lastFrameAt: 0,
            lastSeenAt: Date.now()
          };
          rooms.set(deviceId, room);
        } else {
          // If PIN changed on the child's device, disconnect old viewers so they re-authenticate
          const pinUnchanged = verifyPin(pin, room.pinSalt, room.pinHash);
          room.pinSalt = pinSalt;
          room.pinHash = pinHash;
          room.deviceWs = ws;
          room.deviceInfo = deviceInfo;
          room.lastSeenAt = Date.now();

          if (!pinUnchanged && room.viewers.size > 0) {
            broadcastToViewers(room, {
              type: 'force_disconnect',
              message: 'PIN perangkat diperbarui. Silakan masuk kembali.'
            });
            for (const viewer of room.viewers) {
              try {
                viewer.close(4003, 'PIN updated');
              } catch {
                // ignore
              }
            }
            room.viewers.clear();
          }
        }

        ws.role = 'device';
        ws.deviceId = deviceId;

        sendJson(ws, {
          type: 'registered',
          deviceId,
          viewerCount: room.viewers.size,
          streamConfig: room.streamConfig
        });

        broadcastToViewers(room, {
          type: 'device_status',
          online: true,
          deviceInfo: room.deviceInfo,
          viewerCount: room.viewers.size
        });

        syncStreamControlToDevice(room);
        break;
      }

      case 'device_telemetry': {
        if (ws.role !== 'device' || !ws.deviceId) return;
        const room = rooms.get(ws.deviceId);
        if (!room || room.deviceWs !== ws) return;

        room.lastSeenAt = Date.now();
        if (msg.battery !== undefined) {
          room.deviceInfo.battery = clamp(msg.battery, 0, 100, room.deviceInfo.battery);
        }
        if (msg.charging !== undefined) {
          room.deviceInfo.charging = Boolean(msg.charging);
        }
        if (msg.screenOn !== undefined) {
          room.deviceInfo.screenOn = Boolean(msg.screenOn);
        }
        if (msg.width !== undefined && msg.height !== undefined) {
          room.deviceInfo.width = clamp(msg.width, 100, 4320, room.deviceInfo.width);
          room.deviceInfo.height = clamp(msg.height, 100, 4320, room.deviceInfo.height);
          room.deviceInfo.orientation =
            room.deviceInfo.width > room.deviceInfo.height ? 'landscape' : 'portrait';
        }
        if (msg.currentApp !== undefined) {
          room.deviceInfo.currentApp = String(msg.currentApp || '').slice(0, 80);
        }
        if (Array.isArray(msg.topApps)) {
          room.deviceInfo.topApps = msg.topApps.slice(0, 8).map((item) => ({
            name: String(item?.name || '').slice(0, 60),
            minutes: clamp(item?.minutes, 0, 1440, 0)
          }));
        }
        if (msg.restLocked !== undefined) {
          room.deviceInfo.restLocked = Boolean(msg.restLocked);
        }

        broadcastToViewers(room, {
          type: 'device_status',
          online: true,
          deviceInfo: room.deviceInfo,
          viewerCount: room.viewers.size
        });
        break;
      }

      case 'child_ack': {
        if (ws.role !== 'device' || !ws.deviceId) return;
        const room = rooms.get(ws.deviceId);
        if (!room || room.deviceWs !== ws) return;

        if (msg.restLocked !== undefined) {
          room.deviceInfo.restLocked = Boolean(msg.restLocked);
        }

        broadcastToViewers(room, {
          type: 'child_ack',
          event: String(msg.event || '').slice(0, 40),
          message: String(msg.message || '').slice(0, 160),
          restLocked: room.deviceInfo.restLocked,
          ts: Date.now()
        });
        break;
      }

      case 'join_viewer': {
        const rate = checkRateLimit(clientIp);
        if (!rate.allowed) {
          sendJson(ws, {
            type: 'join_error',
            code: 'RATE_LIMITED',
            message: `Terlalu banyak percobaan gagal. Coba lagi dalam ${rate.retryAfterSec} detik.`
          });
          return;
        }

        const deviceId = normalizeDeviceId(msg.deviceId);
        const pin = String(msg.pin || '').trim();
        const room = rooms.get(deviceId);

        if (!room) {
          sendJson(ws, {
            type: 'join_error',
            code: 'DEVICE_OFFLINE',
            message:
              'Perangkat dengan kode tersebut belum aktif. Pastikan tombol "Mulai Bagikan Layar" di HP anak sudah dinyalakan.'
          });
          return;
        }

        if (!verifyPin(pin, room.pinSalt, room.pinHash)) {
          const remaining = recordFailedPin(clientIp);
          sendJson(ws, {
            type: 'join_error',
            code: 'INVALID_PIN',
            message:
              remaining > 0
                ? `PIN salah. Sisa percobaan: ${remaining}x.`
                : 'PIN salah. Akses ditahan sementara 1 menit.'
          });
          return;
        }

        clearFailedPin(clientIp);

        // Detach from old room if viewer switched devices
        if (ws.role === 'viewer' && ws.deviceId && rooms.has(ws.deviceId)) {
          const prevRoom = rooms.get(ws.deviceId);
          prevRoom.viewers.delete(ws);
          syncStreamControlToDevice(prevRoom);
        }

        ws.role = 'viewer';
        ws.deviceId = deviceId;
        ws.supportsH264 = Boolean(msg.supportsH264);
        ws.supportsE2ee = Boolean(msg.supportsE2ee);
        ws.needsKeyframe = ws.supportsH264;
        room.viewers.add(ws);

        const isOnline = Boolean(
          room.deviceWs && room.deviceWs.readyState === WebSocket.OPEN
        );
        const activeCodec = resolveRoomCodec(room);
        const activeE2ee = resolveRoomE2ee(room);
        room.streamConfig.codec = activeCodec;
        room.streamConfig.e2ee = activeE2ee;

        sendJson(ws, {
          type: 'joined',
          deviceId,
          online: isOnline,
          deviceInfo: room.deviceInfo,
          streamConfig: room.streamConfig,
          viewerCount: room.viewers.size
        });

        // Immediately send recent cached keyframe/JPEG if compatible with viewer codec & E2EE state
        if (
          room.lastFrame &&
          Date.now() - room.lastFrameAt < 15_000 &&
          ws.readyState === WebSocket.OPEN
        ) {
          const cachedHeader = room.lastFrame[0];
          const cachedBase = cachedHeader & 0x7f;
          const cachedIsE2ee = (cachedHeader & 0x80) !== 0;
          const compatible =
            cachedIsE2ee === activeE2ee &&
            ((activeCodec === 'h264' && cachedBase === FRAME_TYPE_H264_KEY) ||
              (activeCodec === 'jpeg' && cachedBase === FRAME_TYPE_JPEG));
          if (compatible) {
            ws.needsKeyframe = false;
            ws.send(room.lastFrame, { binary: true });
          }
        }

        broadcastToViewers(room, {
          type: 'viewer_count',
          viewerCount: room.viewers.size
        });

        syncStreamControlToDevice(room, true);
        break;
      }

      case 'update_stream_config': {
        if (ws.role !== 'viewer' || !ws.deviceId) return;
        const room = rooms.get(ws.deviceId);
        if (!room || !room.viewers.has(ws)) return;

        if (msg.fps !== undefined) {
          room.streamConfig.fps = clamp(msg.fps, 2, 30, room.streamConfig.fps);
        }
        if (msg.quality !== undefined) {
          room.streamConfig.quality = clamp(msg.quality, 20, 85, room.streamConfig.quality);
        }
        if (msg.maxWidth !== undefined) {
          room.streamConfig.maxWidth = clamp(msg.maxWidth, 320, 1080, room.streamConfig.maxWidth);
        }
        if (msg.bitrateKbps !== undefined) {
          room.streamConfig.bitrateKbps = clamp(
            msg.bitrateKbps,
            250,
            4000,
            room.streamConfig.bitrateKbps
          );
        }
        if (msg.paused !== undefined) {
          room.streamConfig.paused = Boolean(msg.paused);
        }
        if (msg.audioEnabled !== undefined) {
          room.streamConfig.audioEnabled = Boolean(msg.audioEnabled);
        }

        broadcastToViewers(room, {
          type: 'stream_config_updated',
          streamConfig: room.streamConfig
        });

        syncStreamControlToDevice(room, true);
        break;
      }

      case 'parent_command': {
        if (ws.role !== 'viewer' || !ws.deviceId) return;
        const room = rooms.get(ws.deviceId);
        if (!room || !room.viewers.has(ws)) return;
        if (!room.deviceWs || room.deviceWs.readyState !== WebSocket.OPEN) {
          sendJson(ws, {
            type: 'command_error',
            message: 'HP anak sedang offline, perintah tidak terkirim.'
          });
          return;
        }

        const command = String(msg.command || '');
        if (command === 'notify') {
          const text = String(msg.message || 'Orang tua memanggilmu!').trim().slice(0, 200);
          sendJson(room.deviceWs, {
            type: 'parent_command',
            command: 'notify',
            message: text
          });
        } else if (command === 'lock_rest') {
          const enabled = Boolean(msg.enabled);
          const text = String(msg.message || 'Waktunya istirahat / belajar dulu ya!').trim().slice(0, 200);
          const durationMin = clamp(msg.durationMin, 0, 480, 0);
          room.deviceInfo.restLocked = enabled;
          sendJson(room.deviceWs, {
            type: 'parent_command',
            command: 'lock_rest',
            enabled,
            message: text,
            durationMin
          });
          broadcastToViewers(room, {
            type: 'device_status',
            online: true,
            deviceInfo: room.deviceInfo,
            viewerCount: room.viewers.size
          });
        } else if (command === 'pointer') {
          const x = Math.min(1, Math.max(0, Number(msg.x) || 0.5));
          const y = Math.min(1, Math.max(0, Number(msg.y) || 0.5));
          sendJson(room.deviceWs, {
            type: 'parent_command',
            command: 'pointer',
            x,
            y
          });
        }
        break;
      }

      case 'request_keyframe': {
        if (ws.role !== 'viewer' || !ws.deviceId) return;
        const room = rooms.get(ws.deviceId);
        if (!room || !room.viewers.has(ws)) return;
        ws.needsKeyframe = true;
        syncStreamControlToDevice(room, true);
        break;
      }

      default:
        break;
    }
  });

  ws.on('close', () => {
    if (!ws.deviceId || !rooms.has(ws.deviceId)) return;
    const room = rooms.get(ws.deviceId);

    if (ws.role === 'device' && room.deviceWs === ws) {
      room.deviceWs = null;
      room.lastSeenAt = Date.now();
      broadcastToViewers(room, {
        type: 'device_status',
        online: false,
        deviceInfo: room.deviceInfo,
        viewerCount: room.viewers.size
      });
    } else if (ws.role === 'viewer') {
      room.viewers.delete(ws);
      broadcastToViewers(room, {
        type: 'viewer_count',
        viewerCount: room.viewers.size
      });
      syncStreamControlToDevice(room);
    }
  });

  ws.on('error', () => {
    // Handled by 'close'
  });
});

// Protocol-level heartbeat + stale room cleanup every 25 seconds
const heartbeatTimer = setInterval(() => {
  const now = Date.now();

  for (const ws of wss.clients) {
    if (ws.isAlive === false) {
      ws.terminate();
      continue;
    }
    ws.isAlive = false;
    try {
      ws.ping();
    } catch {
      // ignore
    }
  }

  for (const [deviceId, room] of rooms.entries()) {
    const deviceOffline = !room.deviceWs || room.deviceWs.readyState !== WebSocket.OPEN;
    if (deviceOffline && room.viewers.size === 0 && now - room.lastSeenAt > ROOM_TTL_MS) {
      rooms.delete(deviceId);
    }
  }

  for (const [ip, record] of failedPinAttempts.entries()) {
    if (now > record.resetAt) {
      failedPinAttempts.delete(ip);
    }
  }
}, 25_000);

wss.on('close', () => {
  clearInterval(heartbeatTimer);
});

if (require.main === module) {
  server.listen(PORT, HOST, () => {
    console.log(`[KidWatch Relay] Server berjalan di http://${HOST}:${PORT}`);
    console.log(`[KidWatch Relay] Endpoint WebSocket: ws://${HOST}:${PORT}/ws`);
  });
}

module.exports = { app, server, wss, rooms };
