const { get, run } = require('../database/db');

/**
 * Idempotency Guard Middleware
 * Deduplicates retried client mutations using `X-Idempotency-Key` header (or `req.body.clientOpId`).
 * Requests without a key pass straight through unchanged.
 */
const idempotencyGuard = async (req, res, next) => {
    const rawKey = req.get('X-Idempotency-Key') || req.body?.clientOpId;
    const opId = typeof rawKey === 'string' ? rawKey.trim() : '';

    if (!opId) {
        return next();
    }

    try {
        const existing = await get(
            'SELECT status_code, response_json FROM processed_client_ops WHERE op_id = ?',
            [opId]
        );
        if (existing) {
            let parsed = {};
            try {
                parsed = JSON.parse(existing.response_json);
            } catch {
                parsed = {};
            }
            const responseBody = (parsed && typeof parsed === 'object' && !Array.isArray(parsed))
                ? { ...parsed, deduplicated: true }
                : parsed;
            return res.status(existing.status_code || 200).json(responseBody);
        }
    } catch (err) {
        console.error('[Idempotency] Lookup error:', err.message);
        // Fail open on lookup error so legitimate traffic is not blocked
        return next();
    }

    const originalJson = res.json.bind(res);
    let saved = false;

    res.json = (body) => {
        if (!saved && res.statusCode >= 200 && res.statusCode < 300) {
            saved = true;
            const userId = req.user?.id || 'anon';
            const method = req.method || 'POST';
            const reqPath = req.originalUrl || req.url || '';
            const statusCode = res.statusCode || 200;
            let serialized = '{}';
            try {
                serialized = JSON.stringify(body ?? {});
            } catch {
                serialized = '{}';
            }

            run(
                `INSERT OR IGNORE INTO processed_client_ops
                 (op_id, user_id, method, path, status_code, response_json, created_at)
                 VALUES (?, ?, ?, ?, ?, ?, ?)`,
                [opId, userId, method, reqPath, statusCode, serialized, Date.now()]
            )
                .then(() => originalJson(body))
                .catch((saveErr) => {
                    console.error('[Idempotency] Save error:', saveErr.message);
                    originalJson(body);
                });
            return res;
        }
        return originalJson(body);
    };

    return next();
};

module.exports = { idempotencyGuard };
