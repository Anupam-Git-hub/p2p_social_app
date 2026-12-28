# Deployment & Next Steps Guide

Follow these steps to deploy the **Cloudflare Live Directory Worker** and publish the **P2P Room** web app to **GitHub Pages**.

---

## Step 1: Deploy the Cloudflare Worker (`p2p-signal`)

The live rooms directory (`/lobby`, `/rooms`) and encrypted Knock handshakes run inside `worker/`.

1. Open a terminal inside the `worker/` folder:
   ```bash
   cd worker
   npm install
   ```
2. Log in to your Cloudflare account (if not already logged in):
   ```bash
   npx wrangler login
   ```
3. Deploy the Worker and Durable Objects:
   ```bash
   npx wrangler deploy
   ```
   > **Note:** `worker/wrangler.toml` preserves `SignalRoom` (`v1`) and adds `LobbyDurableObject` (`v2`) so you can deploy directly over your existing `p2p-signal` Worker on the Cloudflare Free Plan.
4. *(Optional Security Hardening)* Once your GitHub Pages URL is live, open `worker/wrangler.toml` and change `ALLOWED_ORIGINS = "*"` to your GitHub Pages origin, then run `npx wrangler deploy` again:
   ```toml
   ALLOWED_ORIGINS = "https://<your-github-username>.github.io,http://localhost:3000"
   ```

---

## Step 2: Push All Files to GitHub

From the project root folder:

```bash
git add .
git commit -m "Add live rooms directory, public room privacy controls, P2P history sync, and Vite Pages workflow"
git push origin main
```

---

## Step 3: Enable GitHub Pages (Vite Build Action)

`.github/workflows/deploy-pages.yml` automatically runs `bun install && bun run build` and deploys `dist/` whenever you push to `main`.

1. Open your repository on GitHub.
2. Go to **Settings → Pages**.
3. Under **Build and deployment → Source**, select **GitHub Actions**.
4. Open the **Actions** tab to watch **Deploy P2P Room to GitHub Pages** finish, then open your live `https://<your-github-username>.github.io/<repo-name>/` URL.

---

## Step 4: Download the Native Android APKs (Offline Nearby Share)

`.github/workflows/build-android.yml` automatically builds both APKs on every push to `main` (and via manual **Run workflow** trigger) with no signing secrets required:

1. Open your repository on GitHub and click the **Actions** tab.
2. Select **Build Android APK** and open the latest green run.
3. Scroll to **Artifacts** and download:
   - **`P2P-Room-debug`** (`P2P-Room-debug.apk`) — ready to install directly on Android 8.0+ phones for testing and everyday sideloading.
   - **`P2P-Room-release-unsigned`** (`P2P-Room-release-unsigned.apk`) — R8-minified release build ready to sign with your own keystore if publishing.

