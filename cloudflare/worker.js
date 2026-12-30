
const cors = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Methods": "POST, GET, OPTIONS",
  "Access-Control-Allow-Headers": "Content-Type",
  "Content-Type": "application/json; charset=utf-8",
};

function reply(data, status = 200) {
  return new Response(JSON.stringify(data), { status, headers: cors });
}

async function sha256(value) {
  const bytes = new TextEncoder().encode(value);
  const digest = await crypto.subtle.digest("SHA-256", bytes);
  return [...new Uint8Array(digest)]
    .map((b) => b.toString(16).padStart(2, "0"))
    .join("");
}

export default {
  async fetch(request, env) {
    if (request.method === "OPTIONS") {
      return new Response(null, { status: 204, headers: cors });
    }

    const url = new URL(request.url);

    if (request.method === "GET" && url.pathname === "/health") {
      return reply({ ok: true, service: "People Sync Beta API" });
    }

    if (request.method !== "POST" || !["/activate", "/validate"].includes(url.pathname)) {
      return reply({ error: "Not found" }, 404);
    }

    let body;
    try {
      body = await request.json();
    } catch {
      return reply({ error: "Invalid JSON" }, 400);
    }

    const key = String(body.key || "").trim().toUpperCase();
    const deviceId = String(body.deviceId || "").trim();

    if (!key || !deviceId || key.length > 128 || deviceId.length > 256) {
      return reply({ error: "Key and deviceId are required" }, 400);
    }

    const keyHash = await sha256(key);
    const deviceHash = await sha256(deviceId);
    const now = Math.floor(Date.now() / 1000);

    const license = await env.DB.prepare(
      "SELECT id, duration_days, max_devices, is_active FROM beta_keys WHERE key_hash = ? LIMIT 1"
    ).bind(keyHash).first();

    if (!license || license.is_active !== 1) {
      return reply({ valid: false, code: "INVALID_KEY", message: "Ключ недействителен или отключён" }, 403);
    }

    const existing = await env.DB.prepare(
      "SELECT activated_at FROM beta_devices WHERE key_id = ? AND device_hash = ? LIMIT 1"
    ).bind(license.id, deviceHash).first();

    if (url.pathname === "/activate" && !existing) {
      await env.DB.prepare(`
        INSERT INTO beta_devices (key_id, device_hash, activated_at, last_seen_at)
        SELECT ?, ?, ?, ?
        WHERE (SELECT COUNT(*) FROM beta_devices WHERE key_id = ?) < ?
        ON CONFLICT(key_id, device_hash) DO NOTHING
      `).bind(license.id, deviceHash, now, now, license.id, license.max_devices).run();
    }

    const device = await env.DB.prepare(
      "SELECT activated_at FROM beta_devices WHERE key_id = ? AND device_hash = ? LIMIT 1"
    ).bind(license.id, deviceHash).first();

    if (!device) {
      return reply({ valid: false, code: "DEVICE_LIMIT", message: "Достигнут лимит в 15 устройств" }, 403);
    }

    const expiresAt = device.activated_at + Number(license.duration_days) * 86400;

    if (now >= expiresAt) {
      return reply({ valid: false, code: "EXPIRED", message: "Срок действия Beta-доступа истёк", expiresAt }, 403);
    }

    await env.DB.prepare(
      "UPDATE beta_devices SET last_seen_at = ? WHERE key_id = ? AND device_hash = ?"
    ).bind(now, license.id, deviceHash).run();

    return reply({
      valid: true,
      durationDays: Number(license.duration_days),
      expiresAt,
      remainingSeconds: expiresAt - now,
      maxDevices: Number(license.max_devices),
    });
  },
};
