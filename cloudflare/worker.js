const json = (data, status = 200) =>
  new Response(JSON.stringify(data), {
    status,
    headers: {
      "content-type": "application/json; charset=utf-8",
      "access-control-allow-origin": "*",
      "access-control-allow-methods": "POST, OPTIONS",
      "access-control-allow-headers": "content-type"
    }
  });

async function sha256(value) {
  const bytes = new TextEncoder().encode(value);
  const digest = await crypto.subtle.digest("SHA-256", bytes);
  return [...new Uint8Array(digest)].map(x => x.toString(16).padStart(2, "0")).join("");
}

export default {
  async fetch(request, env) {
    if (request.method === "OPTIONS") return new Response(null, {
      headers: {
        "access-control-allow-origin": "*",
        "access-control-allow-methods": "POST, OPTIONS",
        "access-control-allow-headers": "content-type"
      }
    });

    const url = new URL(request.url);
    if (request.method !== "POST" || url.pathname !== "/v1/beta/activate") {
      return json({ ok: false, error: "not_found" }, 404);
    }

    try {
      const body = await request.json();
      const key = String(body.key || "").trim().toUpperCase().replace(/\s+/g, "");
      const deviceId = String(body.deviceId || "").trim();

      if (!/^[A-Z0-9-]{20,64}$/.test(key) || deviceId.length < 8 || deviceId.length > 256) {
        return json({ ok: false, error: "invalid_request" }, 400);
      }

      const keyHash = await sha256(key);
      const deviceHash = await sha256(deviceId);
      const now = Math.floor(Date.now() / 1000);

      const license = await env.DB.prepare(
        "SELECT id, duration_days, max_devices, is_active FROM beta_keys WHERE key_hash = ? LIMIT 1"
      ).bind(keyHash).first();

      if (!license || license.is_active !== 1) {
        return json({ ok: false, error: "invalid_key" }, 403);
      }

      const existing = await env.DB.prepare(
        "SELECT activated_at FROM beta_devices WHERE key_id = ? AND device_hash = ? LIMIT 1"
      ).bind(license.id, deviceHash).first();

      if (existing) {
        const expiresAt = existing.activated_at + license.duration_days * 86400;
        if (now >= expiresAt) return json({ ok: false, error: "expired", expiresAt }, 403);
        await env.DB.prepare(
          "UPDATE beta_devices SET last_seen_at = ? WHERE key_id = ? AND device_hash = ?"
        ).bind(now, license.id, deviceHash).run();
        return json({ ok: true, activatedAt: existing.activated_at, expiresAt, remainingSeconds: expiresAt - now, maxDevices: license.max_devices });
      }

      // Conditional insert: a key cannot exceed its device cap, even when requests arrive together.
      const inserted = await env.DB.prepare(`
        INSERT INTO beta_devices (key_id, device_hash, activated_at, last_seen_at)
        SELECT ?, ?, ?, ?
        WHERE (SELECT COUNT(*) FROM beta_devices WHERE key_id = ?) < ?
        ON CONFLICT(key_id, device_hash) DO NOTHING
      `).bind(license.id, deviceHash, now, now, license.id, license.max_devices).run();

      const registered = await env.DB.prepare(
        "SELECT activated_at FROM beta_devices WHERE key_id = ? AND device_hash = ? LIMIT 1"
      ).bind(license.id, deviceHash).first();

      if (!registered) {
        const countRow = await env.DB.prepare(
          "SELECT COUNT(*) AS count FROM beta_devices WHERE key_id = ?"
        ).bind(license.id).first();
        return json({ ok: false, error: "device_limit", maxDevices: license.max_devices, registeredDevices: countRow?.count ?? license.max_devices }, 403);
      }

      const expiresAt = registered.activated_at + license.duration_days * 86400;
      return json({ ok: true, activatedAt: registered.activated_at, expiresAt, remainingSeconds: expiresAt - now, maxDevices: license.max_devices });
    } catch (error) {
      console.error("Beta activation error", error);
      return json({ ok: false, error: "server_error" }, 500);
    }
  }
};
