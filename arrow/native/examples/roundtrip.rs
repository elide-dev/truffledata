//! Pipe one bounded IPC stream through both writers for the PyArrow differential check.
use std::io::{self, Read, Write};
use truffledata_arrow::{DIRECTORY_STRIDE, MAX_COLUMNS, MAX_INPUT, decode, encode, encode_batch};

fn main() {
    let mut input = Vec::new();
    io::stdin()
        .take(MAX_INPUT as u64 + 1)
        .read_to_end(&mut input)
        .unwrap();
    let mut directory = [0; 8 + MAX_COLUMNS * DIRECTORY_STRIDE];
    let used = decode(&input, &mut directory).expect("invalid or unsupported IPC");
    let directory = &directory[..used];
    let size = encode(&input, directory, &mut []).unwrap();
    let mut fresh = vec![0; size];
    let mut retained = vec![0xa5; size];
    assert_eq!(encode(&input, directory, &mut fresh), Ok(size));
    assert_eq!(encode_batch(&input, directory, &mut retained), Ok(size));
    assert_eq!(fresh, retained);
    io::stdout().write_all(&retained).unwrap();
}
