# Wayward Sun — Agent Instructions

Pure Android app (Kotlin, Compose, Material 3, Glance widget) bootstrapped from `_template`, plus a Next.js app on Vercel that is the only Solcast client. Neon Postgres stores the latest snapshot and half-hour history.

## Domain

- Package: `com.brian.solwidget`
- Solcast hobbyist rooftop endpoints only (not the commercial lat/lng PV power API)
- Default resource ID: `84d7-8b52-33f3-bd7b`
- Default cache URL: `https://wayward-sun-brianandkathi.vercel.app` (`AppStorage.DEFAULT_CACHE_URL`). The previous `sol-widget` Vercel host and `*.workers.dev` URLs are legacy and rewrite to this default.
- Never hardcode a Solcast API key or an Enphase key, client secret, or token. Never put them in the APK, git, or a committed env file. Solcast stays in the Vercel env var `SOLCAST_API_KEY`. Enphase uses `ENPHASE_API_KEY`, `ENPHASE_CLIENT_ID`, and `ENPHASE_CLIENT_SECRET`. The rotating refresh token is stored in `fetch_state`, not in the Android app.
- The web app (`web/`) is the **only** Solcast HTTP client and the only Enphase client. Live and the widget `GET /cache` (`CacheApi`). Live, the widget, and the phone History tab also `GET /history` for the green trace. They must not call `api.solcast.com.au`, `api.enphaseenergy.com`, or Tesla. Whole-house energy is loaded by a separate process into `house_energy` and `house_energy_day` (`web/db/006_house_energy.sql`). `GET /history` returns `house` and `houseDays`, or empty arrays when those tables are missing. `/cache` does not repeat them.
- No `CACHE_SECRET`. No device `PUT /cache`. Cache JSON is public at the site URL.
- Daily hobbyist limit is 10 HTTP requests per UTC day. A forecast call requests 14 days (`hours=336`) and an estimated-actuals call requests 7 days (`hours=168`). Solcast runs only from `GET /cron`, and only on eight America/Detroit slots from 6:00am through 11:30pm (every 2.5 hours). The 6:00am and 6:30pm slots also call estimated actuals. That is 8 forecast requests and 2 actuals requests. `GET /cache` never calls Solcast. There is no manual refresh.
- Neon function `solpull` (`web/functions/solpull.ts`) on Neon project `wayward-sun` calls `GET /cron` every 30 minutes across the UTC hours that contain that awake window in both daylight and standard time (`0,30 10-23 * * *` and `0,30 0-4 * * *`). The route decides whether the Detroit clock is on a slot. The function only forwards the request; it does not call Solcast. Vercel Hobby cron calls `GET /cron` once a day at 12:30 UTC (the 8:30am daylight-time slot). A repeated slot does not call Solcast again. Set `CRON_SECRET` on Vercel and on the Neon function so the route requires `Authorization: Bearer`.
- Open-Meteo for stored history is fetched by the web app when `SITE_LAT` and `SITE_LNG` are set and the last weather write is older than 1 hour. The phone still fetches its own Open-Meteo for the widget.

## Layout

```
com.brian.solwidget/
├── data/          # AppStorage, CacheApi, SolcastApi (parse only), ForecastRepository, models
├── ui/            # screens, PowerChart, theme
├── viewmodel/
├── widget/        # Glance ForecastWidget
├── work/          # 5-hour WorkManager cache download; hourly weather
└── util/

web/               # Next.js on Vercel (only Solcast and Enphase client)
├── db/001_init.sql
├── src/app/       # /, /cache, /health, /history, /cron, /enphase/connect, /enphase/callback
└── src/lib/       # quota gate, DTE port, interval upsert
```

## Vercel and Neon

- Project root is `web/`. Database is Neon via `DATABASE_URL`.
- `fetch_state` is the latest Solcast snapshot, quota counters, and the Enphase token fields. `intervals` is one row per Solcast `period_end` (actual kW, forecast kW, temp °F, precip %, rate band and cents). `actual_source` is `enphase` for measured production. `sun_days` holds sunrise and sunset. `house_energy` is one complete half-hour of whole-house watt-hours (`period_end` matches `intervals.period_end`). `house_energy_day` is the America/Detroit daily total.
- Forecast kW is replaced only while that period is still in the future. Rate cents stick at first insert. Temp and precip take the newest Open-Meteo value.
- `GET /history` serves the web chart, the phone History tab, and the green trace on Live and the widget. The cache forecast starts at the latest pull, so past half-hours come from stored history (Enphase measured kW, otherwise estimated actuals, or the frozen forecast until either arrives). When a past half-hour has both, green is the measurement and gold is the stored Solcast forecast. An Enphase half-hour is not replaced by a later Solcast estimate. The History tab shares the Live layer toggles (Solcast, Enphase, Temp, Precip, Buy, Sell, Ecobee) in the navigation drawer. Solcast is the gold forecast, drawn at half opacity for periods that have already ended. Enphase is the green measured trace.
- Enphase credentials for the existing HomeEnergyManager app live in `ENPHASE_DIR` (`credentials.json` and `tokens.json`), outside this repo. A refresh writes the new refresh token back to that folder. Enphase runs only from `GET /cron`, and only when that app is connected and the last production pull is an hour old. It reads site production (`production_meter`, or `production_micro` when the site has no meter) and rolls 15-minute or 5-minute watt-hours into the existing half-hour rows. That call does not spend Solcast quota. `/cache` never calls Enphase. The homeowner grants access once at `/enphase/connect`.
- Do not add `CACHE_SECRET` back. Do not put the Solcast key in the Android app.
- Weather on the phone stays Open-Meteo and does not go through Solcast.

## Rules

- Dark solar dashboard palette in `SolColors` (web uses the same hex values)
- Version catalog for dependencies
- No Retrofit / Hilt / Room unless the app outgrows HttpURLConnection + DataStore
- No Prisma. SQL lives in `web/db/` and `web/src/lib/store.ts`
- Widget chart is a bitmap (`ChartBitmapRenderer`); the in-app chart is Compose Canvas; the web chart is a canvas
- Keep live (green) and forecast (gold) visually distinct, with a now marker
- Fixed axis ranges: solar 0–8 kW, precip 0–100%, temp -20–100°F, rates 0–40¢. No dashed 8 kW capacity line. Buy and sell are separate layer toggles and share the cent scale. That 0–40¢ axis is labeled every 10¢ when buy, sell, or both are on and solar, temperature, and precipitation are off. It is shown on the app and the website only.
- DTE Dynamic Peak Pricing (D1.8) hours live in `DteTou.kt` and `web/src/lib/dte.ts` (`America/Detroit`). Hours are year-round. Keep the cent constants in sync. The chart fills a buy area (effective import cents, magenta `#E57FD8`) and a sell area (Rider 18 outflow plus PSCR, green `#7BD88F`) as steps down to 0¢, including off-peak. The home-screen widget uses the same buy and sell colors. Each area fades from a light wash at the top of the rate scale to clear at 0¢, with a thin edge. Sell is drawn over buy. The areas sit behind solar, temperature, and precipitation. The web chart uses stored half-hour cents when present and fills gaps from the schedule. App and web Rates metadata show plan id (`D1.8` / Rider 18 Cat1), DTE marketing base cents, and this site's effective volumetric import cents from a dated bill (`RATES_AS_OF`: base + PSCR + other volumetric). Do not scrape DTE. Show cents on the app and the website, not the widget.
- Local weather on the phone is Open-Meteo only (no API key, do not use Solcast). Overlay on the power chart: precip bars in teal `#4DD0C8` and a `#E6E1F0` outdoor temp line (dashed and 30% opaque at night, the same color above and below freezing). When the visible °F range crosses 32°F, a dotted white reference at 25% alpha is labeled `32°`. Ecobee stops at the last sample that is not after now. The setpoint is a solid `#FFF176` line, 1dp on Android and 1.5 CSS px on the web. When System Setting is heat, draw only the heat setpoint; when it is cool, draw only the cool setpoint; in auto or when the setting is unknown, use the cool setpoint when indoor is above it, the heat setpoint when indoor is below it, and the closer setpoint in the deadband. There is no separate indoor line. Too warm fills `#4DA3FF` at 40% between indoor and the cool setpoint, with a 1dp full-opacity edge on the indoor side. Too cool fills `#FF9800` at 50% the same way. The deadband has no fill and no edge. °F labels stay on the left whenever Temp or Ecobee is on. The fitted °F axis uses the tightest round step that covers the visible temperatures. The deadband has no fill and no edge. The now line is white at 60% alpha. The widget uses these same layer colors. When Ecobee is on, the shared °F axis fits the visible outdoor and indoor values; otherwise outdoor stays on −20–100°F. Hourly `weather_refresh` WorkManager + in-app hourly weather refresh. Solcast stays on Vercel and runs only on the Detroit slot schedule (8 forecasts, 2 actuals, 10 requests per UTC day). App WorkManager only re-downloads `/cache`. Do not show a current-kW hero number.
- The app Live chart uses `ForecastSnapshot.range()`: 2 local days before today through the end of 2 local days after (fixed x-axis, not data extents). The widget uses `widgetChartRange()`: the prior 48 hours through the next 72 hours. The website charts the selected Sunday–Saturday week, or one day, in America/Detroit. The phone History tab charts the selected Sunday–Saturday week in America/Detroit.
