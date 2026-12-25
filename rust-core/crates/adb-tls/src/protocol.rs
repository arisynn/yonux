use thiserror::Error;

pub const A_CNXN: u32 = 0x4e58_4e43;
pub const A_AUTH: u32 = 0x4854_5541;
pub const A_OPEN: u32 = 0x4e45_504f;
pub const A_OKAY: u32 = 0x5941_4b4f;
pub const A_CLSE: u32 = 0x4553_4c43;
pub const A_WRTE: u32 = 0x4554_5257;

pub const ADB_PROTOCOL_VERSION: u32 = 0x0100_0001;
pub const ADB_MAX_DATA: u32 = 1024 * 1024;
pub const ADB_HEADER_LEN: usize = 24;

#[derive(Debug, Error)]
pub enum ProtocolError {
    #[error("packet too short: {0} bytes")]
    TooShort(usize),
    #[error("invalid header magic: expected 0x{expected:08x}, got 0x{got:08x}")]
    BadMagic { expected: u32, got: u32 },
    #[error("truncated payload: expected {expected} bytes, got {got}")]
    TruncatedPayload { expected: usize, got: usize },
    #[error("checksum mismatch: expected 0x{expected:08x}, got 0x{got:08x}")]
    BadChecksum { expected: u32, got: u32 },
    #[error("payload exceeds ADB_MAX_DATA ({0} bytes)")]
    PayloadTooLarge(usize),
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AdbPacket {
    pub command: u32,
    pub arg0: u32,
    pub arg1: u32,
    pub payload: Vec<u8>,
}

impl AdbPacket {
    pub fn new(command: u32, arg0: u32, arg1: u32, payload: Vec<u8>) -> Self {
        Self {
            command,
            arg0,
            arg1,
            payload,
        }
    }

    pub fn cnxn(banner: &str) -> Self {
        let mut payload = banner.as_bytes().to_vec();
        if !payload.ends_with(&[0]) {
            payload.push(0);
        }
        Self::new(A_CNXN, ADB_PROTOCOL_VERSION, ADB_MAX_DATA, payload)
    }

    pub fn open_shell(local_id: u32, command: &str) -> Self {
        let mut payload = format!("shell:{command}").into_bytes();
        payload.push(0);
        Self::new(A_OPEN, local_id, 0, payload)
    }

    pub fn checksum(data: &[u8]) -> u32 {
        data.iter().fold(0u32, |acc, &b| acc.wrapping_add(b as u32))
    }

    pub fn encode(&self) -> Result<Vec<u8>, ProtocolError> {
        if self.payload.len() > ADB_MAX_DATA as usize {
            return Err(ProtocolError::PayloadTooLarge(self.payload.len()));
        }
        let mut out = Vec::with_capacity(ADB_HEADER_LEN + self.payload.len());
        out.extend_from_slice(&self.command.to_le_bytes());
        out.extend_from_slice(&self.arg0.to_le_bytes());
        out.extend_from_slice(&self.arg1.to_le_bytes());
        out.extend_from_slice(&(self.payload.len() as u32).to_le_bytes());
        out.extend_from_slice(&Self::checksum(&self.payload).to_le_bytes());
        out.extend_from_slice(&(self.command ^ 0xffff_ffff).to_le_bytes());
        out.extend_from_slice(&self.payload);
        Ok(out)
    }

    pub fn decode(bytes: &[u8]) -> Result<Self, ProtocolError> {
        if bytes.len() < ADB_HEADER_LEN {
            return Err(ProtocolError::TooShort(bytes.len()));
        }
        let command = u32::from_le_bytes(bytes[0..4].try_into().unwrap());
        let arg0 = u32::from_le_bytes(bytes[4..8].try_into().unwrap());
        let arg1 = u32::from_le_bytes(bytes[8..12].try_into().unwrap());
        let data_len = u32::from_le_bytes(bytes[12..16].try_into().unwrap()) as usize;
        let data_crc = u32::from_le_bytes(bytes[16..20].try_into().unwrap());
        let magic = u32::from_le_bytes(bytes[20..24].try_into().unwrap());

        let expected_magic = command ^ 0xffff_ffff;
        if magic != expected_magic {
            return Err(ProtocolError::BadMagic {
                expected: expected_magic,
                got: magic,
            });
        }
        if data_len > ADB_MAX_DATA as usize {
            return Err(ProtocolError::PayloadTooLarge(data_len));
        }
        let remaining = bytes.len() - ADB_HEADER_LEN;
        if remaining < data_len {
            return Err(ProtocolError::TruncatedPayload {
                expected: data_len,
                got: remaining,
            });
        }
        let payload = bytes[ADB_HEADER_LEN..ADB_HEADER_LEN + data_len].to_vec();
        let actual_crc = Self::checksum(&payload);
        if actual_crc != data_crc {
            return Err(ProtocolError::BadChecksum {
                expected: data_crc,
                got: actual_crc,
            });
        }
        Ok(Self {
            command,
            arg0,
            arg1,
            payload,
        })
    }
}
