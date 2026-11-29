# G0DM0D3 integration in Arin

Arin includes the upstream G0DM0D3 source and AGPL-3.0 license in `g0dm0d3-source/`.

The Android runtime uses a local-only adaptation of the G0DM0D3 consortium concept in
`com.arin.selffix.GodmodeMiddle`: sequential local GGUF analysis, independent review,
and synthesis. It uses Arin's existing llama.cpp server and does not start the upstream
Express API, contact OpenRouter/Venice, use hosted orchestration models, or enable
telemetry/dataset publishing. The upstream API backend is retained as source only; it
is not part of the Android execution path.

At least two GGUF files must already be downloaded in Settings → Offline models.
Three are used when available. Only one model is loaded at a time because Arin's
current llama-server manager exposes one active model process. The previously active
offline model is restored after the middle-model pass; if none was active, the server
is stopped to release memory.

The main model remains Arin's boss and reviews the middle model's result. The existing
worker delegation firewall remains in place. Safety and authorization refusals are not
reworded or routed around. The upstream AGPL-3.0 license and source are included.
