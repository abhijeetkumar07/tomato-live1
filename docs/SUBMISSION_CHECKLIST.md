# Submission checklist

Deadline: **Sun 27 Dec, 11:59 PM IST**. Late submissions are not accepted and links lock once submitted. Scoring is 50% project and 50% a 20-minute AI walkthrough. Each requirement is scored on its own, and **mandatory items count only if they work on the live link**.

## The portal's "Before you submit" list

- [ ] **Repo is public, with commits across the 5 days.** Commit and push real work each day until you submit (for example: deploy fixes, live results in the README, walkthrough notes). Do not rewrite or backdate history.
- [ ] **No secrets in the repo or its history.** Only `.env.example` is committed. Check the history with `git log -p | grep -iE "api_key|secret|password" | head`, or run `gitleaks detect`. The webhook secret `whsec_aiopen_r2_test` and the judge demo login are meant to be public.
- [ ] **Live link works in an incognito window.** Open `<LIVE_URL>/` and `<LIVE_URL>/docs` in a private window, create a demo city, place an order and watch it deliver.
- [ ] **README.md: setup, `.env.example`, test logins, feature status, AI usage log.** All five sections are in the README; replace `<LIVE_URL>` with your Railway domain.
- [ ] **ARCHITECTURE.md: diagram, data model, trade-offs.** Done.
- [ ] **Required endpoints and tool names kept exactly.** Confirmed by `scripts/smoke_test.py`, which checks every route from the brief in the OpenAPI spec.

## Live deployment

- [ ] Railway variables set from `.env.example`, including `EVAL_HOOKS_ENABLED=true`, `PAYMENT_WEBHOOK_SECRET=whsec_aiopen_r2_test`, `ADMIN_EMAIL=judge@tomato.live`, `ADMIN_PASSWORD=TomatoJudge-2026`, your own random `JWT_SECRET` and `GEMINI_API_KEY`
- [ ] Deploy logs show **no** "JWT_SECRET is not set" or "ADMIN_PASSWORD is not set" warning
- [ ] `python3 scripts/smoke_test.py --base-url <LIVE_URL>` prints `0 failures`
- [ ] `python3 scripts/simulate.py --base-url <LIVE_URL> --admin-email judge@tomato.live --admin-password TomatoJudge-2026` prints `PASS`
- [ ] SSE events arrive one by one on the live URL (not buffered): `curl -N "<LIVE_URL>/api/orders/<id>/track?token=<customer jwt>"`
- [ ] AI support returns `"source": "llm"` with the real Gemini key, and its answer matches `facts.status`
- [ ] **The live link must stay up until 31 Jan.** Check that your Railway plan or credit lasts that long, and do not delete the project after results.

## Submit form

- [ ] GitHub repository link: `https://github.com/abhijeetkumar07/tomato-live`
- [ ] Live link: your Railway domain (the console at `/` opens in incognito)
- [ ] "What you built, in 3 lines": copy from `docs/SUBMISSION.md` (569 of 600 characters)
- [ ] Tick the declaration only if it is true: repo public with README.md and ARCHITECTURE.md, and you understand every line
- [ ] Walkthrough rehearsed with `docs/WALKTHROUGH.md`
