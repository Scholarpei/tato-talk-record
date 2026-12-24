# Vendored tatotalk-cli

Local copy of https://github.com/Jhoan-JS/tatotalk-cli at commit
`b278fa413b2d976581feb6fd8e6de0fda10a0eca`.

Only local change: `src/transport.rs` caps a gzip-packed RPC response at 64 MiB
after decompression. Upstream calls `read_to_end` without a limit, so a
malicious or broken server could exhaust memory. Re-vendor from upstream once a
fixed release is published.
