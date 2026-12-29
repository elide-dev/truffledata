#![forbid(unsafe_code)]
#![doc = include_str!("../README.md")]

pub const HEADER: usize = 5;

#[derive(Debug, PartialEq, Eq)]
pub enum Error {
    InvalidFlag,
    Compression,
    Limit,
    Capacity(usize),
    Truncated,
}

/// Validate a complete prefix before reserving any payload memory.
pub fn inspect(header: &[u8; HEADER], maximum: u32) -> Result<u32, Error> {
    match header[0] {
        0 => {}
        1 => return Err(Error::Compression),
        _ => return Err(Error::InvalidFlag),
    }
    let size = u32::from_be_bytes([header[1], header[2], header[3], header[4]]);
    if size > maximum {
        Err(Error::Limit)
    } else {
        Ok(size)
    }
}

/// Write just the prefix. The payload may live in a separate scatter/gather buffer.
pub fn prefix(out: &mut [u8], size: u32) -> Result<(), Error> {
    let header = out.get_mut(..HEADER).ok_or(Error::Capacity(HEADER))?;
    header[0] = 0;
    header[1..].copy_from_slice(&size.to_be_bytes());
    Ok(())
}

#[derive(Clone, Copy, Default)]
pub struct Decoder {
    header: [u8; HEADER],
    filled: usize,
    copied: usize,
    maximum: u32,
}

impl Decoder {
    pub fn new(maximum: u32) -> Self {
        Self {
            maximum,
            ..Self::default()
        }
    }

    pub fn finish(&self) -> Result<(), Error> {
        if self.filled == 0 {
            Ok(())
        } else {
            Err(Error::Truncated)
        }
    }

    /// Consumes at most one message. Errors leave the decoder unchanged.
    pub fn read<'a>(
        &mut self,
        input: &'a [u8],
        scratch: &'a mut [u8],
    ) -> Result<(usize, Option<&'a [u8]>), Error> {
        let mut next = *self;
        let n = (HEADER - next.filled).min(input.len());
        next.header[next.filled..next.filled + n].copy_from_slice(&input[..n]);
        next.filled += n;
        if next.filled < HEADER {
            *self = next;
            return Ok((n, None));
        }
        let size = inspect(&next.header, next.maximum)? as usize;
        let payload = &input[n..];
        if next.copied == 0 && payload.len() >= size {
            *self = Self::new(next.maximum);
            return Ok((n + size, Some(&payload[..size])));
        }
        if scratch.len() < size {
            return Err(Error::Capacity(size));
        }
        let count = (size - next.copied).min(payload.len());
        scratch[next.copied..next.copied + count].copy_from_slice(&payload[..count]);
        next.copied += count;
        if next.copied == size {
            *self = Self::new(next.maximum);
            Ok((n + count, Some(&scratch[..size])))
        } else {
            *self = next;
            Ok((n + count, None))
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn splits_and_coalescing() {
        let bytes = [0, 0, 0, 0, 3, 7, 8, 9, 0, 0, 0, 0, 0];
        for split in 0..8 {
            let mut decoder = Decoder::new(3);
            let mut scratch = [0; 3];
            assert_eq!(
                decoder.read(&bytes[..split], &mut scratch),
                Ok((split, None))
            );
            if split > 0 {
                assert_eq!(decoder.finish(), Err(Error::Truncated));
            }
            let (used, msg) = decoder.read(&bytes[split..], &mut scratch).unwrap();
            assert_eq!(used, 8 - split);
            assert_eq!(msg.unwrap(), &[7, 8, 9]);
            assert_eq!(decoder.read(&bytes[8..], &mut []), Ok((5, Some(&[][..]))));
            assert_eq!(decoder.finish(), Ok(()));
        }
    }

    #[test]
    fn retry_and_limits() {
        let mut d = Decoder::new(2);
        assert_eq!(
            d.read(&[0, 0, 0, 0, 2, 7], &mut []),
            Err(Error::Capacity(2))
        );
        let mut scratch = [0; 2];
        for byte in [0, 0, 0, 0, 2, 7] {
            assert_eq!(d.read(&[byte], &mut scratch), Ok((1, None)));
        }
        assert_eq!(d.read(&[8], &mut scratch), Ok((1, Some(&[7, 8][..]))));
        assert_eq!(inspect(&[1, 0, 0, 0, 0], 2), Err(Error::Compression));
        assert_eq!(inspect(&[2, 0, 0, 0, 0], 2), Err(Error::InvalidFlag));
        let mut h = [0; 5];
        prefix(&mut h, u32::MAX).unwrap();
        assert_eq!(inspect(&h, 2), Err(Error::Limit));
        assert_eq!(prefix(&mut h[..4], 1), Err(Error::Capacity(5)));
    }
}
