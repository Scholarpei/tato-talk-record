# Vendored tatotalk-cli

Local copy of https://github.com/Jhoan-JS/tatotalk-cli at commit
`b278fa413b2d976581feb6fd8e6de0fda10a0eca`.

Only local change: `src/transport.rs` caps a gzip-packed RPC response at 64 MiB
after decompression. Upstream calls `read_to_end` without a limit, so a
malicious or broken server could exhaust memory. Re-vendor from upstream once a
fixed release is published.

Second local change: `src/types/{mod,dialog,entity}.rs` accept the newer
`channel#D31A961E` constructor next to `channel#450B7115`, and the chats vector
of `messages.dialogs` falls back to the first chat-headed vector when the
server omits a referenced chat. Upstream only knew the old constructor and
required an exact count match, which failed with "failed to locate chats
vector" once a newer-layout channel led the vector.
