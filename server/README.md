# PN ROOM server (version 7)

One Cloudflare Worker with one Durable Object. It runs the shared chat room, the call
signalling relay and the admin panel. The code is a single file: `src/index.js`.
The file `/workspace/agent/kept/pn-room-worker-v7.js` is the same file for pasting in the dashboard.

## What it does

- Chat: one global room. Messages stay for 1 hour. A new phone gets the last hour on connect.
- Photos: JPEG up to about 150 KB (the page shrinks them before sending).
- Delete and edit: the sender can remove or change their own message. It disappears for everyone.
  The server keeps a copy for 7 days, marked deleted or edited, with the sender ID and name.
- Admin: the admin enters the code from the hidden entry on Home (tap the PN ROOM title 7 times).
  The admin can see the list (including deleted copies with IDs) and delete any message for everyone.
- Calls: rooms call-1 to call-5 and video-1 to video-5. The server only relays WebRTC signalling
  between people in the same room. No limit on people is set here.
- Sender IDs are never sent to ordinary phones. Only admin sockets get the ID list.

## Settings

- `ADMIN_CODE` (secret, set in the Cloudflare dashboard or with `wrangler secret put`). It is never
  stored in the repo. Without it the admin login is refused.
- Durable Object binding `CHAT` (class `ChatRoom`, SQLite storage, migration tag `v1`), set in
  `wrangler.toml` for command-line deploys.

## Limits (in `src/index.js`)

| Limit | Value |
| --- | --- |
| Text per message | 3500 characters (the page splits longer text at 3000) |
| Photo | 260000 base64 characters (about 190 KB of JPEG) |
| Frame size | 300000 bytes |
| Chat, edit, delete per phone | 40 per minute |
| Call signalling per phone | 600 per minute |
| Wrong admin codes | 10 per 15 minutes (shared) |
| Admin session | 30 days, stored only as a hash |

## Deploy

Dashboard (no command line): see `/workspace/agent/kept/pn-room-worker-v7-deploy-steps.txt`.

Command line (needs Node.js and the Cloudflare login on your own computer):

```
cd server
npx wrangler login
npx wrangler secret put ADMIN_CODE
npx wrangler deploy
```

The deploy prints the address, for example `https://pn-room.<subdomain>.workers.dev`.
Put that address in `app/src/main/assets/config.json` as `"server"` (the value must start with https).

## Local test

```
cd server
printf 'ADMIN_CODE=your-test-code\n' > .dev.vars   # local file, ignored by git, never commit it
npx wrangler dev --local --port 18787 --ip 127.0.0.1
```

`.dev.vars` and `.wrangler/` are in `.gitignore`. The page can be pointed at a local server only
with `?server=http://127.0.0.1:PORT` (browser tests). The app never uses that.
