'use strict';

/**
 * ANL Backend — invite-code auth + per-session key delivery (SPEC.md §5.1).
 *
 * Phase 1: offline-mode server, no Microsoft/Mojang auth.
 * Seam for real account verification is left in POST /session validation logic.
 *
 * Environment variables (set before running in production):
 *   ANL_BLOB_URL       URL to the .anlpack blob on a static host/CDN
 *   ANL_BLOB_SHA256    SHA-256 hex of that blob file
 *   ANL_MOD_VERSION    version string to report (e.g. "1.0.1")
 *   ANL_MC_VERSION     Minecraft version (default "1.21.1")
 *   ANL_AES_KEY        32-byte AES key as 64 hex chars (NEVER commit a real key)
 *   ANL_PORT           listen port (default 3000)
 *   ANL_INVITE_FILE    path to invite-codes JSON (default ./invite-codes.json)
 *   ANL_SESSION_TTL_S  session TTL in seconds (default 3600)
 */

const express     = require('express');
const rateLimit   = require('express-rate-limit');
const { v4: uuidv4 } = require('uuid');
const crypto      = require('crypto');
const fs          = require('fs');
const path        = require('path');

const PORT          = parseInt(process.env.ANL_PORT ?? '3000', 10);
const SESSION_TTL   = parseInt(process.env.ANL_SESSION_TTL_S ?? '3600', 10);
const INVITE_FILE   = process.env.ANL_INVITE_FILE ?? path.join(__dirname, 'invite-codes.json');
const BLOB_URL      = process.env.ANL_BLOB_URL ?? 'http://localhost:3000/blob/decoy.anlpack';
const BLOB_SHA256   = process.env.ANL_BLOB_SHA256 ?? '';
const MOD_VERSION   = process.env.ANL_MOD_VERSION ?? '1.0.0-decoy';
const MC_VERSION    = process.env.ANL_MC_VERSION ?? '1.21.1';
// In production the owner sets ANL_AES_KEY to the real 64-hex-char key.
// Here we fall back to a deterministic test key so dev works without env setup.
const AES_KEY_HEX   = process.env.ANL_AES_KEY ?? 'a'.repeat(64);

// ---- in-memory session store (use Redis/DB in production) ----

/** @type {Map<string, {sessionId, keyToken, expiresAt, username, used}>} */
const sessions = new Map();

function purgeExpired() {
    const now = Date.now();
    for (const [id, s] of sessions) if (s.expiresAt < now) sessions.delete(id);
}
setInterval(purgeExpired, 60_000);

// ---- invite-code store ----

function loadInvites() {
    try { return JSON.parse(fs.readFileSync(INVITE_FILE, 'utf8')); }
    catch { return []; }
}
function saveInvites(list) {
    fs.writeFileSync(INVITE_FILE, JSON.stringify(list, null, 2), 'utf8');
}

// ---- app ----

const app = express();
app.use(express.json());
app.disable('x-powered-by');

// Rate limiters
const sessionLimiter = rateLimit({ windowMs: 60_000, max: 10, standardHeaders: true, legacyHeaders: false });
const keyLimiter     = rateLimit({ windowMs: 60_000, max: 20, standardHeaders: true, legacyHeaders: false });

// Optional: serve the blob from this process during dev
// In production the blob lives on a static CDN; this is just for local testing.
const blobPath = path.join(__dirname, '..', 'anl-packager', 'build', 'test.anlpack');
if (fs.existsSync(blobPath)) {
    app.get('/blob/decoy.anlpack', (_req, res) => {
        res.setHeader('Content-Type', 'application/octet-stream');
        res.sendFile(blobPath);
    });
}

/**
 * POST /session
 * body: { invite, username, launcherVersion }
 * -> 200 { sessionId, keyToken, expiresAt, blobUrl, blobSha256, modVersion, mcVersion }
 * -> 403 on bad/expired/exhausted invite
 */
app.post('/session', sessionLimiter, (req, res) => {
    const { invite, username, launcherVersion } = req.body ?? {};
    if (!invite || !username) return res.status(400).json({ error: 'invite and username required' });

    const invites = loadInvites();
    const entry   = invites.find(i => i.code === invite && i.active);
    if (!entry)                      return res.status(403).json({ error: 'invalid or inactive invite code' });
    if (entry.uses >= entry.maxUses) return res.status(403).json({ error: 'invite code exhausted' });

    // Consume the invite use
    entry.uses++;
    saveInvites(invites);

    const sessionId  = uuidv4();
    const keyToken   = crypto.randomBytes(32).toString('hex');
    const expiresAt  = Math.floor(Date.now() / 1000) + SESSION_TTL;

    sessions.set(sessionId, { sessionId, keyToken, expiresAt, username, used: false });

    console.log(`[session] ${username} invited by '${entry.label}' -> session ${sessionId}`);

    // Compute live sha256 of the blob if available and not configured via env
    let sha256 = BLOB_SHA256;
    if (!sha256 && fs.existsSync(blobPath)) {
        sha256 = crypto.createHash('sha256').update(fs.readFileSync(blobPath)).digest('hex');
    }

    res.json({ sessionId, keyToken, expiresAt, blobUrl: BLOB_URL, blobSha256: sha256,
               modVersion: MOD_VERSION, mcVersion: MC_VERSION });
});

/**
 * GET /key?session=<id>&keyToken=<token>
 * -> 200 { alg, key }  (single-fetch: marks session as used)
 * -> 403/410 on invalid/expired/already-used session
 */
app.get('/key', keyLimiter, (req, res) => {
    const { session: sessionId, keyToken } = req.query;
    if (!sessionId || !keyToken) return res.status(400).json({ error: 'session and keyToken required' });

    purgeExpired();
    const s = sessions.get(sessionId);
    if (!s)                         return res.status(410).json({ error: 'session expired or not found' });
    if (s.keyToken !== keyToken)    return res.status(403).json({ error: 'invalid keyToken' });
    if (Math.floor(Date.now() / 1000) > s.expiresAt) {
        sessions.delete(sessionId);
        return res.status(410).json({ error: 'session expired' });
    }
    if (s.used) return res.status(403).json({ error: 'key already fetched for this session' });

    s.used = true; // single-fetch enforcement
    console.log(`[key] delivered to session ${sessionId} (${s.username})`);

    res.json({ alg: 'AES-256-GCM', key: AES_KEY_HEX });
});

// Health check
app.get('/health', (_req, res) => res.json({ ok: true, sessions: sessions.size }));

app.listen(PORT, () => {
    console.log(`ANL backend listening on :${PORT}`);
    console.log(`  blob URL   : ${BLOB_URL}`);
    console.log(`  invite file: ${INVITE_FILE}`);
    console.log(`  session TTL: ${SESSION_TTL}s`);
    if (AES_KEY_HEX === 'a'.repeat(64))
        console.warn('  WARNING: using default test AES key — set ANL_AES_KEY in production');
});
