#[cfg(test)]
mod tests {
    use super::super::{
        digest_group_order, format_ts, json_escape, log_message_to,
        media_matches, msglog_should_rotate, parse_datetime, parse_peer_spec, parse_tz,
        read_peer_log_from, rotate_msglog, trim_msg_trailing, unique_path, write_input_peer,
        MSGLOG_MAX_BYTES,
    };
    use crate::types::{MessageItem, Peer};

    #[test]
    fn msglog_rotate_threshold_and_keep() {
        assert!(!msglog_should_rotate(0));
        assert!(!msglog_should_rotate(MSGLOG_MAX_BYTES));
        assert!(msglog_should_rotate(MSGLOG_MAX_BYTES + 1));

        let base = std::env::temp_dir().join(format!("tatotalk-rot-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&base);
        std::fs::create_dir_all(&base).unwrap();
        let p = base.join("channel_9.jsonl");
        std::fs::write(&p, "x\n").unwrap();
        rotate_msglog(&base, &p);
        assert!(!p.exists(), "original file should have been moved");
        assert_eq!(std::fs::read_dir(base.join("archive")).unwrap().count(), 1);
        for _ in 0..4 {
            std::fs::write(&p, "y\n").unwrap();
            rotate_msglog(&base, &p);
            std::thread::sleep(std::time::Duration::from_millis(3));
        }
        assert_eq!(std::fs::read_dir(base.join("archive")).unwrap().count(), 3);
        let _ = std::fs::remove_dir_all(&base);
    }

    #[test]
    fn media_matches_handles_metadata_suffix() {
        assert!(media_matches("[file]", "[file]"));
        assert!(media_matches("[file] p2.bin 22 B", "[file]"));
        assert!(media_matches("[photo] a.jpg 1.2 MB", "[file]"));
        assert!(media_matches("[file] a.zip 1 KB", "[photo]"));
        assert!(!media_matches("", "[file]"));
        assert!(!media_matches("[link preview] x", "[file]"));
    }

    #[test]
    fn parse_draft_from_synthetic_packet() {
        use crate::tl::TLWriter;
        use crate::types::parse_draft;

        let mut w = TLWriter::new();
        w.ctor(0xEE2BB969); // updateDraftMessage
        w.ctor(0x1CB5C415); // peerChannel? use real peerChannel ctor 0xBDDDE532
        let mut p1 = Vec::new();
        p1.extend_from_slice(&0xEE2BB969u32.to_le_bytes()); // updateDraftMessage
        p1.extend_from_slice(&0xBDDDE532u32.to_le_bytes()); // peerChannel
        p1.extend_from_slice(&20000001u32.to_le_bytes());
        p1.extend_from_slice(&0xFD8E711Fu32.to_le_bytes()); // draftMessage
        p1.extend_from_slice(&0u32.to_le_bytes()); // flags = 0
        let msg = b"hello draft 123";
        p1.push(msg.len() as u8);
        p1.extend_from_slice(msg);
        while p1.len() % 4 != 0 {
            p1.push(0);
        }
        p1.extend_from_slice(&1732000000u32.to_le_bytes());

        let d = parse_draft(&p1).expect("should parse the synthetic draft");
        assert_eq!(d.ptype, "channel");
        assert_eq!(d.peer_id, 20000001);
        assert_eq!(d.text, "hello draft 123");

        // empty-draft packet (draft ctor 0xBA4BAEC5)
        let mut p2 = Vec::new();
        p2.extend_from_slice(&0xEE2BB969u32.to_le_bytes());
        p2.extend_from_slice(&0xBDDDE532u32.to_le_bytes());
        p2.extend_from_slice(&20000001u32.to_le_bytes());
        p2.extend_from_slice(&0xBA4BAEC5u32.to_le_bytes());
        let d2 = parse_draft(&p2).expect("should parse the empty draft");
        assert_eq!(d2.peer_id, 20000001);
        assert_eq!(d2.text, "");
        let _ = w;
    }

    #[test]
    fn parse_typing_and_upload_activities() {
        use crate::types::parse_activities;
        // updateUserTyping#5C486927 { user_id:int, action }
        let mut raw = Vec::new();
        raw.extend_from_slice(&0x5C486927u32.to_le_bytes());
        raw.extend_from_slice(&10000001u32.to_le_bytes());
        raw.extend_from_slice(&0xAA0CD9E4u32.to_le_bytes()); // upload_document
        let acts = parse_activities(&raw);
        assert_eq!(acts.len(), 1);
        assert_eq!(acts[0].kind, "upload_document");
        assert_eq!(acts[0].user_id, 10000001);

        // updateChatUserTyping#9A65EA1F { chat_id, user_id, action }
        let mut raw2 = Vec::new();
        raw2.extend_from_slice(&0x9A65EA1Fu32.to_le_bytes());
        raw2.extend_from_slice(&20000001u32.to_le_bytes());
        raw2.extend_from_slice(&10000001u32.to_le_bytes());
        raw2.extend_from_slice(&0x16BF744Eu32.to_le_bytes()); // typing
        let acts2 = parse_activities(&raw2);
        assert_eq!(acts2.len(), 1);
        assert_eq!(acts2[0].kind, "typing");
        assert_eq!(acts2[0].chat_id, 20000001);

        // updateShort wrapper: ctor + update(typing) + date
        let mut raw3 = Vec::new();
        raw3.extend_from_slice(&0x78D4DEC1u32.to_le_bytes());
        raw3.extend_from_slice(&raw[..12]);
        raw3.extend_from_slice(&0u32.to_le_bytes());
        let acts3 = parse_activities(&raw3);
        assert_eq!(acts3.len(), 1);
        assert_eq!(acts3[0].kind, "upload_document");
    }

    #[test]
    fn trim_trailing_newlines() {
        assert_eq!(trim_msg_trailing("hello world\n"), "hello world");
        assert_eq!(
            trim_msg_trailing(&format!("hello world{}{}", 0x0d as char, 0x0a as char)),
            "hello world"
        );
        assert_eq!(trim_msg_trailing("hello world\n\n\n"), "hello world");
        assert_eq!(trim_msg_trailing("line 1\nline 2\n"), "line 1\nline 2");
        assert_eq!(trim_msg_trailing("abc"), "abc");
        assert_eq!(trim_msg_trailing("  "), "");
    }

    #[test]
    fn msglog_roundtrip_and_versions() {
        let dir = std::env::temp_dir().join("tatotalk-cli-logtest");
        let _ = std::fs::remove_dir_all(&dir);
        let spec = "channel_999";
        let mut m1 = message(7, 1732000000);
        m1.from_id = 42;
        m1.text = "带\"引号\"和\n换行\\反斜杠\t制表 中文OK".to_string();
        log_message_to(&dir, spec, &m1).unwrap();

        let mut m2 = m1.clone();
        m2.text = "编辑后的版本".to_string();
        log_message_to(&dir, spec, &m2).unwrap();

        let mut m3 = m1.clone();
        m3.real_id = 8;
        m3.text = String::new();
        log_message_to(&dir, spec, &m3).unwrap();

        let log = read_peer_log_from(&dir, spec).unwrap();
        assert_eq!(log.len(), 2, "two real_ids aggregate to 2 entries");
        let e7 = log.get(&7).unwrap();
        assert_eq!(e7.versions, 2, "two lines for the same id = 2 versions");
        assert_eq!(e7.text, "编辑后的版本", "latest version wins");
        assert_eq!(e7.from_id, 42);
        assert_eq!(log.get(&8).unwrap().text, "", "empty text roundtrip");

        let path = dir.join(format!("{}.jsonl", spec));
        use std::io::Write as _;
        let mut f = std::fs::OpenOptions::new().append(true).open(&path).unwrap();
        f.write_all(b"this is not json\n").unwrap();
        let log2 = read_peer_log_from(&dir, spec).unwrap();
        assert_eq!(log2.len(), 2, "bad line is skipped");
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn parse_datetime_roundtrip() {
        crate::commands::TZ_OFFSET_SECS.store(8 * 3600, std::sync::atomic::Ordering::Relaxed);
        let t = parse_datetime("2026-11-18 10:30:00").unwrap();
        assert_eq!(format_ts(t), "2026-11-18 10:30:00");
        let t2 = parse_datetime("2026-11-18").unwrap();
        assert_eq!(format_ts(t2), "2026-11-18 00:00:00");
        assert!(parse_datetime("2026-13-01").is_err());
        assert!(parse_datetime("2026-11-18 25:00").is_err());
        assert!(parse_datetime("bad").is_err());
    }

    #[test]
    fn parse_datetime_rejects_impossible_dates() {
        crate::commands::TZ_OFFSET_SECS.store(8 * 3600, std::sync::atomic::Ordering::Relaxed);
        assert!(parse_datetime("2026-02-31").is_err());
        assert!(parse_datetime("2026-04-31").is_err());
        assert!(parse_datetime("2026-00-10").is_err());
        assert!(parse_datetime("2026-13-01").is_err());
        assert!(parse_datetime("2024-02-29").is_ok());
        assert!(parse_datetime("2026-02-29").is_err());
    }

    #[test]
    fn parse_tz_forms() {
        // use imported parse_tz / unique_path / json_escape directly
        assert_eq!(parse_tz("+08:00").unwrap(), 8 * 3600);
        assert_eq!(parse_tz("+0800").unwrap(), 8 * 3600);
        assert_eq!(parse_tz("8").unwrap(), 8 * 3600);
        assert_eq!(parse_tz("-8").unwrap(), -8 * 3600);
        assert_eq!(parse_tz("-05:00").unwrap(), -5 * 3600);
        assert_eq!(parse_tz("-0530").unwrap(), -(5 * 3600 + 30 * 60));
        assert_eq!(parse_tz("0").unwrap(), 0);
        assert!(parse_tz("+15:00").is_err());
        assert!(parse_tz("+08:60").is_err());
        assert!(parse_tz("").is_err());
    }

    #[test]
    fn unique_path_handles_bare_filenames() {
        // unique_path
        let dir = std::env::temp_dir();
        let base = dir.join("tatotalk-cli-uniquetest").to_string_lossy().replace('\\', "/");
        std::fs::create_dir_all(&base).unwrap();
        let p1 = format!("{}/a.txt", base);
        std::fs::write(&p1, b"x").unwrap();
        let p2 = unique_path(&p1);
        assert_eq!(p2, format!("{}/a-2.txt", base));
        std::fs::write("tatotalk-uniq-bare.txt", b"x").unwrap();
        let bare = unique_path("tatotalk-uniq-bare.txt");
        assert!(!bare.starts_with('/'));
        assert!(bare == "tatotalk-uniq-bare-2.txt" || bare == "tatotalk-uniq-bare.txt");
        let _ = std::fs::remove_file("tatotalk-uniq-bare.txt");
        let _ = std::fs::remove_file(&p1);
        let _ = std::fs::remove_dir_all(&base);
    }

    #[test]
    fn json_escape_controls() {
        // json_escape
        assert_eq!(json_escape("a\"b\\c\n\t"), "a\\\"b\\\\c\\n\\t");
        assert_eq!(json_escape("\u{1}"), "\\u0001");
        assert_eq!(json_escape("中文"), "中文");
    }

    fn message(real_id: u32, date_unix: u32) -> MessageItem {
        MessageItem {
            id: 16,
            real_id,
            date_unix,
            text: String::new(),
            peer: Peer { ptype: "channel", id: 1 },
            media: String::new(),
            media_ctor: 0,
            from_id: 10000001,
            reply_to: None,
            fwd_from: 0,
        }
    }

    #[test]
    fn digest_groups_are_contiguous_and_newest_group_first() {
        let hits = vec![
            (10, "Group A".to_string(), String::new(), message(30, 300)),
            (20, "Group B".to_string(), String::new(), message(25, 250)),
            (10, "Group A".to_string(), String::new(), message(20, 200)),
            (10, "Group A".to_string(), String::new(), message(10, 100)),
            (20, "Group B".to_string(), String::new(), message(5, 50)),
        ];

        let groups = digest_group_order(&hits);
        assert_eq!(groups, vec![(10, "Group A".to_string()), (20, "Group B".to_string())]);
        for (peer_id, _) in groups {
            let dates: Vec<u32> = hits
                .iter()
                .filter(|(id, _, _, _)| *id == peer_id)
                .map(|(_, _, _, message)| message.date_unix)
                .collect();
            assert!(dates.windows(2).all(|pair| pair[0] >= pair[1]));
        }
    }

    #[test]
    fn write_input_peer_covers_all_peer_types() {
        use crate::tl::TLWriter;

        let mut w_self = TLWriter::new();
        write_input_peer(&mut w_self, "self", 0).unwrap();
        let b_self = w_self.build();
        assert_eq!(b_self.len(), 4);
        assert_eq!(u32::from_le_bytes(b_self[0..4].try_into().unwrap()), 0x7DA07EC9);

        let mut w_user = TLWriter::new();
        write_input_peer(&mut w_user, "user_10000001", 0x1122334455667788).unwrap();
        let b_user = w_user.build();
        assert_eq!(b_user.len(), 16);
        assert_eq!(u32::from_le_bytes(b_user[0..4].try_into().unwrap()), 0x7B8E7DE6);
        assert_eq!(i32::from_le_bytes(b_user[4..8].try_into().unwrap()), 10000001);
        assert_eq!(u64::from_le_bytes(b_user[8..16].try_into().unwrap()), 0x1122334455667788);

        let mut w_chat = TLWriter::new();
        write_input_peer(&mut w_chat, "chat_30000001", 0).unwrap();
        let b_chat = w_chat.build();
        assert_eq!(b_chat.len(), 8);
        assert_eq!(u32::from_le_bytes(b_chat[0..4].try_into().unwrap()), 0x179BE863);
        assert_eq!(i32::from_le_bytes(b_chat[4..8].try_into().unwrap()), 30000001);

        let mut w_chan = TLWriter::new();
        write_input_peer(&mut w_chan, "channel_20000001", 0xAABBCCDDEEFF0011).unwrap();
        let b_chan = w_chan.build();
        assert_eq!(b_chan.len(), 16);
        assert_eq!(u32::from_le_bytes(b_chan[0..4].try_into().unwrap()), 0x20ADAEF8);
        assert_eq!(i32::from_le_bytes(b_chan[4..8].try_into().unwrap()), 20000001);
        assert_eq!(u64::from_le_bytes(b_chan[8..16].try_into().unwrap()), 0xAABBCCDDEEFF0011);

        assert!(write_input_peer(&mut TLWriter::new(), "invalid_1", 0).is_err());
    }

    #[test]
    fn parse_peer_spec_covers_all_types() {
        assert_eq!(parse_peer_spec("user_10000001"), Some(("user", 10000001)));
        assert_eq!(parse_peer_spec("chat_30000001"), Some(("chat", 30000001)));
        assert_eq!(parse_peer_spec("channel_20000001"), Some(("channel", 20000001)));
        assert_eq!(parse_peer_spec("other_1"), None);
    }
}

#[cfg(test)]
mod dialogs_wire_tests {
    use super::super::build_get_dialogs_req;

    #[test]
    fn get_dialogs_matches_desktop_2_22_layout() {
        let buf = build_get_dialogs_req(200);
        assert_eq!(buf.len(), 28);
        assert_eq!(u32::from_le_bytes(buf[0..4].try_into().unwrap()), 0xA0EE3B73);
        assert_eq!(i32::from_le_bytes(buf[4..8].try_into().unwrap()), 0);
        assert_eq!(i32::from_le_bytes(buf[8..12].try_into().unwrap()), 0);
        assert_eq!(i32::from_le_bytes(buf[12..16].try_into().unwrap()), 0);
        assert_eq!(u32::from_le_bytes(buf[16..20].try_into().unwrap()), 0x7F3B18EA);
        assert_eq!(i32::from_le_bytes(buf[20..24].try_into().unwrap()), 200);
        assert_eq!(i32::from_le_bytes(buf[24..28].try_into().unwrap()), 0);
    }
}
