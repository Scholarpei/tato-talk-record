// TL (Type Language) serialization and deserialization primitives

pub struct TLWriter {
    pub buf: Vec<u8>,
    /// Records why, once an oversized bytes value is written; `build()` refuses to return a corrupt packet.
    pub overflowed: Option<String>,
}

impl TLWriter {
    pub fn new() -> Self {
        TLWriter { buf: Vec::with_capacity(256), overflowed: None }
    }

    pub fn ctor(&mut self, c: u32) -> &mut Self {
        self.buf.extend_from_slice(&c.to_le_bytes());
        self
    }

    pub fn int(&mut self, v: i32) -> &mut Self {
        self.buf.extend_from_slice(&v.to_le_bytes());
        self
    }

    pub fn uint(&mut self, v: u32) -> &mut Self {
        self.buf.extend_from_slice(&v.to_le_bytes());
        self
    }

    pub fn long(&mut self, v: i64) -> &mut Self {
        self.buf.extend_from_slice(&v.to_le_bytes());
        self
    }

    pub fn ulong(&mut self, v: u64) -> &mut Self {
        self.buf.extend_from_slice(&v.to_le_bytes());
        self
    }

    pub fn string(&mut self, s: &str) -> &mut Self {
        self.bytes(s.as_bytes())
    }

    /// A TL bytes/string length prefix is at most 3 bytes (0xFE + 24 bits),
    /// so the limit is 0xFFFFFF = 16,777,215 bytes.
    /// **Lengths above this must be rejected.** Otherwise the high bits are dropped, the length field is wrong,
    /// and the whole TL packet is misaligned from that point (it does not error; it is silently written corrupt).
    pub const MAX_BYTES_LEN: usize = 0xFF_FF_FF;

    /// Write a TL bytes/string.
    /// Returns Result — an oversized value is an error the caller must handle.
    pub fn bytes_checked(&mut self, b: &[u8]) -> Result<&mut Self, String> {
        let n = b.len();
        if n > Self::MAX_BYTES_LEN {
            return Err(format!(
                "TL bytes length {} exceeds limit {} (24-bit length field); refusing to write so the packet is not misaligned",
                n,
                Self::MAX_BYTES_LEN
            ));
        }
        if n < 254 {
            self.buf.push(n as u8);
        } else {
            self.buf.push(0xfe);
            self.buf.push((n & 0xff) as u8);
            self.buf.push(((n >> 8) & 0xff) as u8);
            self.buf.push(((n >> 16) & 0xff) as u8);
        }
        self.buf.extend_from_slice(b);
        while (self.buf.len() % 4) != 0 {
            self.buf.push(0);
        }
        Ok(self)
    }

    /// Backward-compatible write: truncating before a panic does not protect an oversized value, so this
    /// uses the checked error semantics for oversized input — but a `&mut Self` chain cannot return Err.
    /// Compromise: on overflow, write empty bytes and mark overflow for finalize to check.
    pub fn bytes(&mut self, b: &[u8]) -> &mut Self {
        let n = b.len();
        if n > Self::MAX_BYTES_LEN {
            // Record the overflow; finalize will refuse to build
            self.overflowed = Some(format!(
                "TL bytes length {} exceeds the 24-bit limit {}",
                n,
                Self::MAX_BYTES_LEN
            ));
            return self;
        }
        if n < 254 {
            self.buf.push(n as u8);
        } else {
            self.buf.push(0xfe);
            self.buf.push((n & 0xff) as u8);
            self.buf.push(((n >> 8) & 0xff) as u8);
            self.buf.push(((n >> 16) & 0xff) as u8);
        }
        self.buf.extend_from_slice(b);
        while (self.buf.len() % 4) != 0 {
            self.buf.push(0);
        }
        self
    }

    /// Take the serialized result. If an oversized bytes value was written, the panic here is **intentional** —
    /// try_build is the better path when the caller should fail instead.
    pub fn build(self) -> Vec<u8> {
        if let Some(reason) = self.overflowed {
            panic!("TL packet is corrupt, refusing to build: {}", reason);
        }
        self.buf
    }

    /// Safe variant: returns Err when corrupt instead of panicking.
    pub fn try_build(self) -> Result<Vec<u8>, String> {
        if let Some(reason) = self.overflowed {
            return Err(reason);
        }
        Ok(self.buf)
    }

    /// Whether an oversized field was written
    pub fn is_overflowed(&self) -> bool {
        self.overflowed.is_some()
    }
}

pub struct TLReader<'a> {
    pub data: &'a [u8],
    pub pos: usize,
}

impl<'a> TLReader<'a> {
    pub fn new(data: &'a [u8]) -> Self {
        TLReader { data, pos: 0 }
    }

    pub fn remaining(&self) -> usize {
        self.data.len().saturating_sub(self.pos)
    }

    pub fn ctor(&mut self) -> Result<u32, &'static str> {
        self.uint()
    }

    pub fn peek_uint(&self) -> Option<u32> {
        if self.remaining() < 4 { None } else {
            let b = [self.data[self.pos], self.data[self.pos+1], self.data[self.pos+2], self.data[self.pos+3]];
            Some(u32::from_le_bytes(b))
        }
    }

    pub fn uint(&mut self) -> Result<u32, &'static str> {
        if self.remaining() < 4 { return Err("EOF reading uint"); }
        let b = [self.data[self.pos], self.data[self.pos+1], self.data[self.pos+2], self.data[self.pos+3]];
        self.pos += 4;
        Ok(u32::from_le_bytes(b))
    }

    pub fn int(&mut self) -> Result<i32, &'static str> {
        self.uint().map(|u| u as i32)
    }

    pub fn ulong(&mut self) -> Result<u64, &'static str> {
        if self.remaining() < 8 { return Err("EOF reading ulong"); }
        let mut b = [0u8; 8];
        b.copy_from_slice(&self.data[self.pos..self.pos+8]);
        self.pos += 8;
        Ok(u64::from_le_bytes(b))
    }

    pub fn long(&mut self) -> Result<i64, &'static str> {
        self.ulong().map(|u| u as i64)
    }

    pub fn bytes(&mut self) -> Result<Vec<u8>, &'static str> {
        if self.remaining() < 1 { return Err("EOF reading bytes length"); }
        let first = self.data[self.pos];
        let (n, header_len) = if first < 254 {
            (first as usize, 1)
        } else {
            if self.remaining() < 4 { return Err("EOF reading 24-bit bytes length"); }
            let b0 = self.data[self.pos+1] as usize;
            let b1 = self.data[self.pos+2] as usize;
            let b2 = self.data[self.pos+3] as usize;
            ((b2 << 16) | (b1 << 8) | b0, 4)
        };
        self.pos += header_len;
        if self.remaining() < n { return Err("EOF reading bytes payload"); }
        let res = self.data[self.pos..self.pos+n].to_vec();
        self.pos += n;
        // Absolute 4-byte alignment
        self.pos = (self.pos + 3) & !3;
        Ok(res)
    }

    pub fn string(&mut self) -> Result<String, &'static str> {
        let b = self.bytes()?;
        Ok(String::from_utf8_lossy(&b).to_string())
    }
}
