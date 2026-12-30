import { env } from "cloudflare:workers";

const CACHE_KEY_URL = "https://ncell-lite-cache.internal/v1/releases/latest";
const CACHE_TTL_SEC = 300;
const NEPAL_OFFSET_MS = 345 * 60_000; // UTC+05:45 (Nepal Standard Time, no DST)
const DAY_MS = 86_400_000;

const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const VERSION_RE = /^\d{1,3}\.\d{1,3}\.\d{1,3}(?:-[0-9a-z.-]{1,16})?$/i;

interface GitHubAsset {
	name?: unknown;
	browser_download_url?: unknown;
	size?: unknown;
}

interface GitHubRelease {
	tag_name?: unknown;
	name?: unknown;
	body?: unknown;
	html_url?: unknown;
	assets?: unknown;
}

interface CountRow {
	n: number;
}

interface DailyRow {
	day: string;
	dau: number;
}

interface NewDailyRow {
	day: string;
	new_installs: number;
}

interface VersionRow {
	version: string;
	active_7d: number;
	total_installs: number;
}

interface SdkRow {
	sdk: number;
	active_7d: number;
	total_installs: number;
}

function nepalDay(nowMs: number = Date.now(), offsetDays: number = 0): string {
	return new Date(nowMs + NEPAL_OFFSET_MS + offsetDays * DAY_MS).toISOString().slice(0, 10);
}

async function sha256Bytes(input: string): Promise<Uint8Array> {
	const buf = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(input));
	return new Uint8Array(buf);
}

async function computeEtag(payload: string): Promise<string> {
	const hash = await sha256Bytes(payload);
	let hex = "";
	for (let i = 0; i < 8; i++) {
		hex += hash[i].toString(16).padStart(2, "0");
	}
	return `"${hex}"`;
}

async function timingSafeTokenEqual(provided: string, expected: string): Promise<boolean> {
	if (!provided || !expected) return false;
	const [a, b] = await Promise.all([sha256Bytes(provided), sha256Bytes(expected)]);
	return crypto.subtle.timingSafeEqual(a, b);
}

function extractBearerOrQueryToken(request: Request, url: URL): string {
	const auth = request.headers.get("Authorization")?.trim() ?? "";
	if (auth.toLowerCase().startsWith("bearer ")) {
		return auth.slice(7).trim();
	}
	return url.searchParams.get("token")?.trim() ?? "";
}

function etagsMatch(ifNoneMatch: string | null, etag: string): boolean {
	if (!ifNoneMatch || !etag) return false;
	const clean = (v: string) => v.trim().replace(/^W\//i, "");
	const target = clean(etag);
	return ifNoneMatch.split(",").some((part) => {
		const c = clean(part);
		return c === "*" || c === target;
	});
}

function parsePingHeaders(request: Request): { id: string; version: string; sdk: number } | null {
	if (request.headers.get("X-Ping") !== "1") return null;
	const id = request.headers.get("X-Client-Id")?.trim().toLowerCase() ?? "";
	const version = request.headers.get("X-App-Version")?.trim().replace(/^v/i, "") ?? "";
	const sdkRaw = request.headers.get("X-Android-Sdk")?.trim() ?? "";
	const sdk = Number.parseInt(sdkRaw, 10);

	if (!UUID_RE.test(id)) return null;
	if (!VERSION_RE.test(version)) return null;
	if (!Number.isInteger(sdk) || sdk < 24 || sdk > 50) return null;

	return { id, version, sdk };
}

async function recordPing(
	db: D1Database,
	ping: { id: string; version: string; sdk: number },
	day: string,
): Promise<void> {
	try {
		await db.batch([
			db
				.prepare(
					`INSERT INTO installs (id, first_seen, last_seen, version, sdk)
					 VALUES (?1, ?2, ?2, ?3, ?4)
					 ON CONFLICT(id) DO UPDATE SET
					   last_seen = excluded.last_seen,
					   version = excluded.version,
					   sdk = excluded.sdk`,
				)
				.bind(ping.id, day, ping.version, ping.sdk),
			db
				.prepare(
					`INSERT INTO daily_active (day, install_id, version)
					 VALUES (?1, ?2, ?3)
					 ON CONFLICT(day, install_id) DO UPDATE SET
					   version = excluded.version`,
				)
				.bind(day, ping.id, ping.version),
		]);
	} catch (err) {
		console.error(JSON.stringify({ event: "ping_write_failed", error: String(err) }));
	}
}

function slimReleasePayload(raw: GitHubRelease): string | null {
	const tag = typeof raw.tag_name === "string" ? raw.tag_name.trim() : "";
	if (!tag) return null;
	const assets = Array.isArray(raw.assets)
		? (raw.assets as GitHubAsset[])
				.filter(
					(a) =>
						typeof a?.name === "string" &&
						typeof a?.browser_download_url === "string" &&
						(a.name.toLowerCase().endsWith(".apk") || a.name.toLowerCase() === "sha256sums"),
				)
				.map((a) => ({
					name: a.name,
					browser_download_url: a.browser_download_url,
					size: typeof a.size === "number" ? a.size : 0,
				}))
		: [];

	return JSON.stringify({
		tag_name: tag,
		name: typeof raw.name === "string" && raw.name.trim() ? raw.name.trim() : tag,
		body: typeof raw.body === "string" ? raw.body.trim() : "",
		html_url:
			typeof raw.html_url === "string" && raw.html_url.trim()
				? raw.html_url.trim()
				: `https://github.com/${env.GITHUB_REPO}/releases/tag/${tag}`,
		assets,
	});
}

async function handleLatest(request: Request, ctx: ExecutionContext): Promise<Response> {
	const ping = parsePingHeaders(request);
	if (ping) {
		const today = nepalDay();
		ctx.waitUntil(recordPing(env.DB, ping, today));
	}

	const ifNoneMatch = request.headers.get("If-None-Match");
	const cache = caches.default;
	const cacheKey = new Request(CACHE_KEY_URL, { method: "GET" });

	const cached = await cache.match(cacheKey);
	if (cached) {
		const cachedEtag = cached.headers.get("ETag") ?? "";
		if (etagsMatch(ifNoneMatch, cachedEtag)) {
			return new Response(null, {
				status: 304,
				headers: {
					ETag: cachedEtag,
					"Cache-Control": "no-store",
					"X-Cache": "HIT",
				},
			});
		}
		return new Response(cached.body, {
			status: 200,
			headers: {
				"Content-Type": "application/json; charset=utf-8",
				ETag: cachedEtag,
				"Cache-Control": "no-store",
				"X-Cache": "HIT",
			},
		});
	}

	const ghResp = await fetch(`https://api.github.com/repos/${env.GITHUB_REPO}/releases/latest`, {
		headers: {
			Accept: "application/vnd.github+json",
			"User-Agent": "ncell-lite-stats-worker/1.0",
			"X-GitHub-Api-Version": "2022-11-28",
		},
	});

	if (!ghResp.ok) {
		return Response.json(
			{ error: "upstream_github_error", status: ghResp.status },
			{ status: ghResp.status === 404 ? 404 : 502, headers: { "Cache-Control": "no-store" } },
		);
	}

	const raw = (await ghResp.json()) as GitHubRelease;
	const body = slimReleasePayload(raw);
	if (!body) {
		return Response.json(
			{ error: "invalid_upstream_release" },
			{ status: 502, headers: { "Cache-Control": "no-store" } },
		);
	}

	const etag = await computeEtag(body);
	const toCache = new Response(body, {
		status: 200,
		headers: {
			"Content-Type": "application/json; charset=utf-8",
			ETag: etag,
			"Cache-Control": `public, max-age=${CACHE_TTL_SEC}`,
		},
	});
	ctx.waitUntil(cache.put(cacheKey, toCache));

	if (etagsMatch(ifNoneMatch, etag)) {
		return new Response(null, {
			status: 304,
			headers: {
				ETag: etag,
				"Cache-Control": "no-store",
				"X-Cache": "MISS",
			},
		});
	}

	return new Response(body, {
		status: 200,
		headers: {
			"Content-Type": "application/json; charset=utf-8",
			ETag: etag,
			"Cache-Control": "no-store",
			"X-Cache": "MISS",
		},
	});
}

function androidLabel(sdk: number): string {
	const map: Record<number, string> = {
		24: "Android 7.0",
		25: "Android 7.1",
		26: "Android 8.0",
		27: "Android 8.1",
		28: "Android 9",
		29: "Android 10",
		30: "Android 11",
		31: "Android 12",
		32: "Android 12L",
		33: "Android 13",
		34: "Android 14",
		35: "Android 15",
		36: "Android 16",
	};
	return map[sdk] ? `${map[sdk]} (API ${sdk})` : `API ${sdk}`;
}

function escHtml(s: string): string {
	return s
		.replaceAll("&", "&amp;")
		.replaceAll("<", "&lt;")
		.replaceAll(">", "&gt;")
		.replaceAll('"', "&quot;");
}

function renderDashboardHtml(stats: {
	generated_at_nepal_day: string;
	today_dau: number;
	yesterday_dau: number;
	wau_7d: number;
	mau_30d: number;
	total_installs: number;
	new_today: number;
	new_7d: number;
	daily_14d: Array<{ day: string; dau: number; new_installs: number }>;
	versions: VersionRow[];
	android_sdks: SdkRow[];
}): string {
	const maxDau = Math.max(1, ...stats.daily_14d.map((d) => d.dau));
	const bars = stats.daily_14d
		.map((d) => {
			const pct = Math.max(4, Math.round((d.dau / maxDau) * 100));
			const shortDay = d.day.slice(5);
			return `<div class="bar-col" title="${escHtml(d.day)}: ${d.dau} active, +${d.new_installs} new">
				<div class="bar-val">${d.dau}</div>
				<div class="bar-track"><div class="bar-fill" style="height:${pct}%"></div></div>
				<div class="bar-lbl">${escHtml(shortDay)}</div>
			</div>`;
		})
		.join("");

	const versionRows = stats.versions.length
		? stats.versions
				.map(
					(v) =>
						`<tr><td><code>v${escHtml(v.version)}</code></td><td class="num">${v.active_7d}</td><td class="num">${v.total_installs}</td></tr>`,
				)
				.join("")
		: `<tr><td colspan="3" class="muted">No data yet</td></tr>`;

	const sdkRows = stats.android_sdks.length
		? stats.android_sdks
				.map(
					(s) =>
						`<tr><td>${escHtml(androidLabel(s.sdk))}</td><td class="num">${s.active_7d}</td><td class="num">${s.total_installs}</td></tr>`,
				)
				.join("")
		: `<tr><td colspan="3" class="muted">No data yet</td></tr>`;

	return `<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width,initial-scale=1" />
<title>ncell-lite · Active Users</title>
<style>
	:root{--bg:#0d0914;--card:#171123;--border:#2b1f40;--accent:#9b4dff;--pink:#e2136e;--text:#f5f2fa;--muted:#9e92b2}
	*{box-sizing:border-box}
	body{margin:0;background:var(--bg);color:var(--text);font-family:system-ui,-apple-system,Segoe UI,Roboto,sans-serif;line-height:1.45;padding:24px 16px 48px}
	.wrap{max-width:880px;margin:0 auto}
	header{display:flex;justify-content:space-between;align-items:baseline;gap:12px;flex-wrap:wrap;margin-bottom:20px}
	h1{margin:0;font-size:22px;font-weight:700;letter-spacing:-0.02em}
	.badge{font-size:12px;color:var(--muted);background:var(--card);border:1px solid var(--border);padding:4px 10px;border-radius:999px}
	.grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(145px,1fr));gap:12px;margin-bottom:18px}
	.kpi{background:var(--card);border:1px solid var(--border);border-radius:14px;padding:14px 16px}
	.kpi-lbl{font-size:12px;color:var(--muted);text-transform:uppercase;letter-spacing:0.04em}
	.kpi-val{font-size:28px;font-weight:700;margin-top:4px;font-variant-numeric:tabular-nums}
	.kpi-sub{font-size:12px;color:var(--muted);margin-top:2px}
	.kpi.primary{border-color:#652d90;background:linear-gradient(135deg,#24123a 0%,#171123 100%)}
	.card{background:var(--card);border:1px solid var(--border);border-radius:14px;padding:16px 18px;margin-bottom:16px}
	.card h2{margin:0 0 12px;font-size:14px;font-weight:600;color:#d8c9ef;text-transform:uppercase;letter-spacing:0.04em}
	.bars{display:grid;grid-template-columns:repeat(14,minmax(0,1fr));gap:6px;align-items:end;height:148px;padding-top:8px}
	.bar-col{display:flex;flex-direction:column;align-items:center;height:100%}
	.bar-val{font-size:11px;color:var(--muted);margin-bottom:4px;font-variant-numeric:tabular-nums}
	.bar-track{flex:1;width:100%;max-width:26px;background:#221833;border-radius:6px;display:flex;align-items:flex-end;overflow:hidden}
	.bar-fill{width:100%;background:linear-gradient(180deg,var(--pink) 0%,var(--accent) 100%);border-radius:6px 6px 0 0;min-height:3px}
	.bar-lbl{font-size:10px;color:var(--muted);margin-top:6px;font-variant-numeric:tabular-nums}
	.split{display:grid;grid-template-columns:repeat(auto-fit,minmax(280px,1fr));gap:16px}
	table{width:100%;border-collapse:collapse;font-size:13px}
	th,td{padding:8px 6px;border-bottom:1px solid #241935;text-align:left}
	th{color:var(--muted);font-weight:500;font-size:12px}
	td.num,th.num{text-align:right;font-variant-numeric:tabular-nums}
	tr:last-child td{border-bottom:none}
	code{background:#241938;padding:2px 6px;border-radius:6px;color:#e3c8ff}
	.muted{color:var(--muted)}
	footer{margin-top:14px;font-size:12px;color:var(--muted);text-align:center}
</style>
</head>
<body>
<div class="wrap">
	<header>
		<h1>ncell-lite · Active Users</h1>
		<span class="badge">Nepal Day: ${escHtml(stats.generated_at_nepal_day)} (UTC+05:45)</span>
	</header>
	<div class="grid">
		<div class="kpi primary"><div class="kpi-lbl">Today DAU</div><div class="kpi-val">${stats.today_dau}</div><div class="kpi-sub">+${stats.new_today} new today</div></div>
		<div class="kpi"><div class="kpi-lbl">Yesterday</div><div class="kpi-val">${stats.yesterday_dau}</div><div class="kpi-sub">prior Nepal day</div></div>
		<div class="kpi"><div class="kpi-lbl">WAU (7d)</div><div class="kpi-val">${stats.wau_7d}</div><div class="kpi-sub">+${stats.new_7d} new in 7d</div></div>
		<div class="kpi"><div class="kpi-lbl">MAU (30d)</div><div class="kpi-val">${stats.mau_30d}</div><div class="kpi-sub">unique active</div></div>
		<div class="kpi"><div class="kpi-lbl">Total Installs</div><div class="kpi-val">${stats.total_installs}</div><div class="kpi-sub">all-time unique</div></div>
	</div>
	<div class="card">
		<h2>Last 14 Days (DAU)</h2>
		<div class="bars">${bars}</div>
	</div>
	<div class="split">
		<div class="card">
			<h2>App Versions</h2>
			<table>
				<thead><tr><th>Version</th><th class="num">Active (7d)</th><th class="num">Total</th></tr></thead>
				<tbody>${versionRows}</tbody>
			</table>
		</div>
		<div class="card">
			<h2>Android Versions</h2>
			<table>
				<thead><tr><th>Android</th><th class="num">Active (7d)</th><th class="num">Total</th></tr></thead>
				<tbody>${sdkRows}</tbody>
			</table>
		</div>
	</div>
	<footer>Anonymous counts only · Zero PII stored · Append <code>&amp;format=json</code> for JSON</footer>
</div>
</body>
</html>`;
}

async function handleStats(request: Request, url: URL): Promise<Response> {
	const provided = extractBearerOrQueryToken(request, url);
	const authorized = await timingSafeTokenEqual(provided, env.STATS_TOKEN);
	if (!authorized) {
		return Response.json(
			{ error: "unauthorized" },
			{
				status: 401,
				headers: {
					"WWW-Authenticate": 'Bearer realm="ncell-lite-stats"',
					"Cache-Control": "no-store",
				},
			},
		);
	}

	const now = Date.now();
	const today = nepalDay(now, 0);
	const yesterday = nepalDay(now, -1);
	const d7 = nepalDay(now, -6);
	const d14 = nepalDay(now, -13);
	const d30 = nepalDay(now, -29);

	const results = await env.DB.batch([
		env.DB.prepare("SELECT COUNT(*) AS n FROM daily_active WHERE day = ?1").bind(today),
		env.DB.prepare("SELECT COUNT(*) AS n FROM daily_active WHERE day = ?1").bind(yesterday),
		env.DB.prepare("SELECT COUNT(DISTINCT install_id) AS n FROM daily_active WHERE day >= ?1").bind(d7),
		env.DB.prepare("SELECT COUNT(DISTINCT install_id) AS n FROM daily_active WHERE day >= ?1").bind(d30),
		env.DB.prepare("SELECT COUNT(*) AS n FROM installs"),
		env.DB.prepare("SELECT COUNT(*) AS n FROM installs WHERE first_seen = ?1").bind(today),
		env.DB.prepare("SELECT COUNT(*) AS n FROM installs WHERE first_seen >= ?1").bind(d7),
		env.DB
			.prepare("SELECT day, COUNT(*) AS dau FROM daily_active WHERE day >= ?1 GROUP BY day ORDER BY day ASC")
			.bind(d14),
		env.DB
			.prepare(
				"SELECT first_seen AS day, COUNT(*) AS new_installs FROM installs WHERE first_seen >= ?1 GROUP BY first_seen ORDER BY first_seen ASC",
			)
			.bind(d14),
		env.DB
			.prepare(
				`SELECT version,
				        SUM(CASE WHEN last_seen >= ?1 THEN 1 ELSE 0 END) AS active_7d,
				        COUNT(*) AS total_installs
				 FROM installs
				 GROUP BY version
				 ORDER BY active_7d DESC, total_installs DESC`,
			)
			.bind(d7),
		env.DB
			.prepare(
				`SELECT sdk,
				        SUM(CASE WHEN last_seen >= ?1 THEN 1 ELSE 0 END) AS active_7d,
				        COUNT(*) AS total_installs
				 FROM installs
				 GROUP BY sdk
				 ORDER BY active_7d DESC, total_installs DESC`,
			)
			.bind(d7),
	]);

	const scalar = (idx: number): number => ((results[idx]?.results?.[0] as CountRow | undefined)?.n ?? 0);

	const dauMap = new Map<string, number>();
	for (const row of (results[7]?.results ?? []) as DailyRow[]) {
		dauMap.set(row.day, row.dau);
	}
	const newMap = new Map<string, number>();
	for (const row of (results[8]?.results ?? []) as NewDailyRow[]) {
		newMap.set(row.day, row.new_installs);
	}

	const daily14d: Array<{ day: string; dau: number; new_installs: number }> = [];
	for (let offset = -13; offset <= 0; offset++) {
		const day = nepalDay(now, offset);
		daily14d.push({
			day,
			dau: dauMap.get(day) ?? 0,
			new_installs: newMap.get(day) ?? 0,
		});
	}

	const payload = {
		generated_at_nepal_day: today,
		today_dau: scalar(0),
		yesterday_dau: scalar(1),
		wau_7d: scalar(2),
		mau_30d: scalar(3),
		total_installs: scalar(4),
		new_today: scalar(5),
		new_7d: scalar(6),
		daily_14d: daily14d,
		versions: (results[9]?.results ?? []) as VersionRow[],
		android_sdks: (results[10]?.results ?? []) as SdkRow[],
	};

	const wantsJson =
		url.searchParams.get("format") === "json" ||
		!(request.headers.get("Accept") ?? "").includes("text/html");

	if (wantsJson) {
		return Response.json(payload, {
			headers: { "Cache-Control": "no-store" },
		});
	}

	return new Response(renderDashboardHtml(payload), {
		headers: {
			"Content-Type": "text/html; charset=utf-8",
			"Cache-Control": "no-store",
			"X-Robots-Tag": "noindex, nofollow",
		},
	});
}

export default {
	async fetch(request: Request, _env: unknown, ctx: ExecutionContext): Promise<Response> {
		if (request.method !== "GET" && request.method !== "HEAD") {
			return new Response("Method Not Allowed", { status: 405, headers: { Allow: "GET, HEAD" } });
		}

		const url = new URL(request.url);
		switch (url.pathname) {
			case "/latest":
				return handleLatest(request, ctx);
			case "/stats":
				return handleStats(request, url);
			case "/health":
			case "/":
				return new Response("ok\n", {
					status: 200,
					headers: { "Content-Type": "text/plain; charset=utf-8", "Cache-Control": "no-store" },
				});
			default:
				return new Response("Not Found", { status: 404 });
		}
	},
} satisfies ExportedHandler;
