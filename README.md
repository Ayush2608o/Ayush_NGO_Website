# Ayush NGO website

A responsive multi-page NGO website with a Java API for contact forms, donation requests, accounts, profiles, and account-specific donation history.

## Pages

- `index.html` — home page with the 3D Earth hero and public donation request form
- `about.html`, `work.html`, `gallery.html`, `blog.html`, `contact.html`, and `showcase.html` — public site pages
- `login.html` and `signup.html` — account access
- `profile.html` — account profile
- `dashboard.html` — donation requests associated with the signed-in email
- `terms.html` and `privacy.html` — account information

## Run locally

Requires JDK 17 or newer and an internet connection for the first SQLite driver download. From the repository root, run:

```powershell
.\run-backend.ps1
```

The Java server compiles and starts on port `8085`. Open `http://localhost:8085/`. If using a separate Live Server on port `5500`, the frontend connects to the Java API on `8085`.

Accounts, donations, contact messages, volunteer applications, and newsletter signups are stored in `%USERPROFILE%\.ayush-ngo-data\ayushngo.sqlite` locally. Passwords are saved as salted PBKDF2 hashes. On first start, the server imports existing TSV/JSONL records from `DATA_DIR` into SQLite and keeps the original files as a backup. Account sessions are held in memory and end when the Java server restarts, so sign in again after a restart. Local database files are excluded from Git.

## Account and donation behavior

- Signup creates a local account; sign in uses that account's email and password.
- Profile details are scoped to the signed-in account.
- Signed-in users can change their password by confirming the current password in `profile.html`.
- If email recovery is not configured, run `scripts/reset-account-password.ps1` locally to choose a new account password without displaying it in the terminal.
- Donation history matches donation requests by the signed-in account's email address.
- PayU hosted one-time checkout is available when `PAYU_KEY`, `PAYU_SALT`, `PAYU_MODE`, and `PUBLIC_API_URL` are set on the Java API. The backend creates a unique transaction, calculates the SHA-512 request hash, receives PayU's signed return POST, verifies the response hash and original transaction details, and only then records `SUCCEEDED`.
- Use PayU India Merchant Key and Salt (test credentials first), not OAuth client credentials. `PAYU_MODE` is `test` or `live`; live checkout uses `https://secure.payu.in/_payment`. Monthly recurring donations are not enabled.
- Never commit payment credentials. For local test checkout, run `setup-payu.bat`; it asks for the Merchant Key and reads Salt without echoing or saving it. For Render, add `PAYU_KEY`, `PAYU_SALT`, `PAYU_MODE`, and the exact public API origin in `PUBLIC_API_URL` as environment variables, then redeploy. `render.yaml` contains empty secret placeholders. Start with PayU test credentials and switch to live only after PayU activates the merchant account.
- Contact, volunteer, and newsletter forms are stored in SQLite; the Java server does not send email.
- Email-based password recovery, email verification, Google sign in, and administrator access are not configured in the Java SE server.

## API routes

- `GET /api/health`
- `GET /api/auth/csrf`, `GET /api/auth/me`, `GET /api/auth/options`
- `POST /api/auth/register`, `POST /api/auth/login`, `POST /api/auth/logout`, `POST /api/auth/change-password`
- `GET /api/profile/me`, `PUT /api/profile/me`
- `GET /api/donations/me`, `GET /api/donations/me/summary`
- `POST /api/contact`, `POST /api/newsletter`, `POST /api/volunteer`
- `GET /api/payment/config`, `POST /api/payment/order`, `POST /api/payment/verify`
- `GET /api/stats`, `GET /api/projects`, `GET /api/news`, `GET /api/donations/recent`

## Hosting notes

Netlify builds the static frontend with `node scripts/build-site.js` and publishes `dist`. Set `JAVA_API_URL` in the Netlify build environment to the public HTTPS base URL of the Render service. The Render Docker service also serves the site at `/` and the API under `/api`, so its own frontend uses same-origin API requests. Keep `FRONTEND_ORIGIN=https://ayushngo.netlify.app` on the API service when using the Netlify frontend. PayU Merchant Key and Salt belong on the Java API service in Render, not in Netlify frontend variables or `deploy-config.js`; the backend handles hash generation and payment verification server-side. Set `PUBLIC_API_URL` to the exact public Render service origin so PayU can reach `/api/payment/return`.

`backend/Dockerfile` and `render.yaml` provide the Java API container setup. Render's `/var/data` persistent disk holds `ayushngo.sqlite`, so records survive service restarts and redeploys. Keep one API instance for this embedded SQLite database; multiple independent instances would each have a separate local database. Production use still requires a real email verification and reset flow, rate limiting, and a configured PayU account. Recurring payments are not implemented.

## Content and data

Project and news content is illustrative. Verify organizational details, impact claims, addresses, and imagery before publication. Runtime data and credentials are excluded from Git.
