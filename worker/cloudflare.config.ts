import { bindings, defineConfig } from "cf/config";
import * as entrypoint from "./src/index.ts" with { type: "cf-worker" };

export default defineConfig({
	worker: {
		name: "ncell-lite-stats",
		compatibilityDate: "2026-12-30",
		entrypoint,
		observability: {
			enabled: true,
			redactQueryString: true,
			traces: {
				enabled: true,
			},
		},
		env: {
			DB: bindings.d1({
				id: "633e8dff-3572-4437-9df8-3612a35f7b8a",
				name: "ncell-lite-stats",
			}),
			STATS_TOKEN: bindings.secret(),
			GITHUB_REPO: bindings.text("rohityadav-sas/ncell-lite"),
		},
	},
});
