#[cfg(test)]
mod tests {
    use super::super::*;

    fn le32(v: u32) -> [u8; 4] { v.to_le_bytes() }

    /// 2026-11-18 regression: msgs_ack#62D6B459 was mistaken for updateNewChannelMessages,
    /// so a packet with nothing stored was reported as containing a new message.
    /// The following ctor must now be message#81FF9C4A.
    #[test]
    fn ack_ctor_is_not_message_update() {
        let mut raw = Vec::new();
        raw.extend_from_slice(&0x74AE4240u32.to_le_bytes()); // updates
        raw.extend_from_slice(&C_VECTOR.to_le_bytes());
        raw.extend_from_slice(&le32(1));
        raw.extend_from_slice(&0x62D6B459u32.to_le_bytes()); // msgs_ack (old code misread this)
        raw.extend_from_slice(&le32(4));
        raw.extend_from_slice(&le32(123));
        assert_eq!(count_message_updates(&raw), 0);
    }

    #[test]
    fn channel_update_with_message_counts() {
        let mut raw = Vec::new();
        raw.extend_from_slice(&0x74AE4240u32.to_le_bytes());
        raw.extend_from_slice(&C_VECTOR.to_le_bytes());
        raw.extend_from_slice(&le32(1));
        raw.extend_from_slice(&C_UPDATE_NEW_CHANNEL_MESSAGE.to_le_bytes()); // 0x62BA04D9
        raw.extend_from_slice(&0x81FF9C4Au32.to_le_bytes());               // message
        raw.extend_from_slice(&le32(0));                                    // flags placeholder
        assert_eq!(count_message_updates(&raw), 1);
    }

    #[test]
    fn private_update_without_message_is_zero() {
        let mut raw = Vec::new();
        raw.extend_from_slice(&0x74AE4240u32.to_le_bytes());
        raw.extend_from_slice(&C_VECTOR.to_le_bytes());
        raw.extend_from_slice(&le32(1));
        raw.extend_from_slice(&C_UPDATE_NEW_MESSAGE.to_le_bytes());
        raw.extend_from_slice(&le32(0)); // not followed by message
        assert_eq!(count_message_updates(&raw), 0);
    }

    /// 2026-11-19 regression: rpc_error.message is a length-prefixed TL string.
    /// The old code lossy-decoded the whole tail, so the error text started with an extra length byte.
    #[test]
    fn rpc_error_message_strips_length_prefix() {
        let mut raw = Vec::new();
        raw.extend_from_slice(&0x2144CA19u32.to_le_bytes()); // ctor
        raw.extend_from_slice(&400i32.to_le_bytes());        // code
        raw.push(15u8);                                      // TL string len
        raw.extend_from_slice(b"CHANNEL_PRIVATE");
        assert_eq!(rpc_error_message(&raw), "CHANNEL_PRIVATE");

        // 4-byte prefix (len >= 254)
        let mut long_raw = Vec::new();
        long_raw.extend_from_slice(&0x2144CA19u32.to_le_bytes());
        long_raw.extend_from_slice(&420i32.to_le_bytes());
        long_raw.push(0xFE);
        let n = 260usize;
        long_raw.extend_from_slice(&(n as u32).to_le_bytes()[..3]);
        long_raw.extend(std::iter::repeat(b'x').take(n));
        assert_eq!(rpc_error_message(&long_raw).len(), n);
        assert!(rpc_error_message(&long_raw).starts_with("xxx"));
    }

    /// 2026-11-19 regression: judge_response should return clean error text for rpc_error.
    #[test]
    fn judge_response_rpc_error_clean_text() {
        let mut raw = Vec::new();
        raw.extend_from_slice(&0x2144CA19u32.to_le_bytes());
        raw.extend_from_slice(&400i32.to_le_bytes());
        raw.push(15u8);
        raw.extend_from_slice(b"CHANNEL_PRIVATE");
        let err = judge_response(&raw, "test").unwrap_err();
        assert!(err.contains("CHANNEL_PRIVATE"), "actual: {}", err);
        assert!(!err.contains('\u{0f}'), "length prefix leaked: {:?}", err);
    }
}

#[cfg(test)]
mod meta_tests {
    use super::super::*;

    #[test]
    fn human_size_formats() {
        assert_eq!(human_size(0), "");
        assert_eq!(human_size(512), "512 B");
        assert_eq!(human_size(2048), "2 KB");
        assert_eq!(human_size(3 * 1024 * 1024), "3.0 MB");
    }

    #[test]
    fn scan_filename_from_bytes() {
        let mut b = vec![0u8; 24];
        b.extend_from_slice(&0x15590068u32.to_le_bytes());
        b.push(10);
        b.extend_from_slice(b"report.zip");
        assert_eq!(scan_document_filename(&b).as_deref(), Some("report.zip"));
    }

    #[test]
    fn peer_spec_formats() {
        assert_eq!(peer_spec("channel", 20000001), "channel_20000001");
        assert_eq!(peer_spec("user", 10000001), "user_10000001");
    }

    fn tl_str(s: &str) -> Vec<u8> {
        let b = s.as_bytes();
        let mut out = vec![b.len() as u8];
        out.extend_from_slice(b);
        while out.len() % 4 != 0 {
            out.push(0);
        }
        out
    }

    #[test]
    fn parse_user_std_and_legacy_ctors() {
        let mut raw = Vec::new();
        // user#2E13F4C3: Alice (flags=0x0800187B: hash + first_name + username)
        raw.extend_from_slice(&C_USER.to_le_bytes());
        raw.extend_from_slice(&0x0800187Bu32.to_le_bytes());
        raw.extend_from_slice(&10000001u32.to_le_bytes());
        raw.extend_from_slice(&0x1122334455667788u64.to_le_bytes());
        raw.extend_from_slice(&tl_str("Alice"));
        raw.extend_from_slice(&tl_str("alice_demo"));

        // user#2E13F4C3: username only (flags=0x00000009: hash + username)
        raw.extend_from_slice(&C_USER.to_le_bytes());
        raw.extend_from_slice(&0x00000009u32.to_le_bytes());
        raw.extend_from_slice(&10000002u32.to_le_bytes());
        raw.extend_from_slice(&0x8877665544332211u64.to_le_bytes());
        raw.extend_from_slice(&tl_str("bob_demo"));

        // user#BCB626C1: legacy compatibility
        raw.extend_from_slice(&C_USER_POTATO.to_le_bytes());
        raw.extend_from_slice(&0x1000187Bu32.to_le_bytes());
        raw.extend_from_slice(&0x1000u32.to_le_bytes());
        raw.extend_from_slice(&10000003u32.to_le_bytes());
        raw.extend_from_slice(&0x123456789ABCDEF0u64.to_le_bytes());
        raw.extend_from_slice(&tl_str("Charlie"));

        let ents = parse_container_entities(&raw);
        assert_eq!(ents.len(), 3);
        assert_eq!(ents[0].id, 10000001);
        assert_eq!(ents[0].name, "Alice");
        assert_eq!(ents[1].id, 10000002);
        assert_eq!(ents[1].name, "bob_demo");
        assert_eq!(ents[2].id, 10000003);
        assert_eq!(ents[2].name, "Charlie");

        let dict = parse_users_from_raw(&raw);
        assert_eq!(dict.len(), 3);
        assert_eq!(dict[0], (10000001, "Alice".to_string()));
    }
}
