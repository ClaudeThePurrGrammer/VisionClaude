# VisionClaude for Windows + Android (Meta Ray-Ban)

Fork of [mrdulasolutions/visionclaude](https://github.com/mrdulasolutions/visionclaude) (MIT). The original needs a Mac and an iPhone. This fork runs on a **Windows PC + Android phone + Meta Ray-Ban glasses**.

```
Android app  <--ws://PC-IP:18790-->  channel server (Bun, Windows)  <-->  Claude Code session
     ^
Meta Ray-Ban (photo on demand via Meta Wearables DAT SDK)
```

## What changed from upstream
- `ClaudeVision/channel/server.ts`: works on Windows (iMessage endpoint returns 501 off macOS, cross-platform browser opener).
- `ClaudeVision/android/`: new Android client (Kotlin). Text, voice and photo input; glasses capture is on demand only, to save tokens.

## Requirements
- Windows PC with [Bun](https://bun.sh) and [Claude Code](https://claude.com/claude-code)
- Android 12+ phone (minSdk 31), Android Studio
- Meta Ray-Ban glasses, Meta AI app with Developer Mode on, and a verified [Wearables Developer Center](https://wearables.developer.meta.com) account

## 1. Channel server (PC)
```powershell
cd ClaudeVision\channel
bun install
```
Point your Claude Code session's `.mcp.json` at `server.ts`:
```json
{ "mcpServers": { "visionclaude": { "command": "bun", "args": ["C:/path/to/ClaudeVision/channel/server.ts"] } } }
```
Start Claude Code from that folder:
```powershell
claude --dangerously-load-development-channels "server:visionclaude"
```
The token is at `~/.claude/channels/visionclaude/.channel-token`. Dashboard: `http://localhost:18790`.

## 2. Android app
1. Open `ClaudeVision/android` in Android Studio (JDK 21, the bundled jbr works).
2. In the Developer Center, register the app: package `com.example.claude_vision` plus your signing certificate's SHA-256 (base64url, no padding).
3. Create `ClaudeVision/android/local.properties` (never commit it):
   ```
   mwdat.application_id=YOUR_APP_ID
   mwdat.client_token=YOUR_CLIENT_TOKEN
   ```
4. Run on your phone. Enter `ws://<PC Wi-Fi IPv4>:18790/ws` and the token, then connect.
5. Tap **Register glasses**, then **Start glasses**. "Send + photo" now captures from the glasses.

Phone and PC must share a network. For outdoor use, use [Tailscale](https://tailscale.com). Do not port-forward 18790.

## Security
- Anything sent from the phone has the same authority as typing in the Claude Code session. Approvals still happen on the PC.
- The connection is plain `ws://` protected by a token only. Use a trusted network or Tailscale.
- Photos are untrusted input and can contain prompt-injection text.
- Never commit `local.properties`, Meta tokens or the channel token.

## Licence
MIT. Original copyright retained, see `LICENSE`.
