# truffledata-grpc

Feed HTTP/2 DATA payload bytes to one Decoder per stream. Provide the same
scratch contents until a fragmented message completes. The returned slice borrows
the input or scratch only for processing that message. Advance by consumed bytes
and repeat for coalesced frames. On Capacity, grow scratch to the requested
length and retry with the same input. On other errors discard the stream.
Call finish at END_STREAM. Only identity encoding is supported.

For output reserve five bytes followed by the protobuf payload. Call prefix on
the reservation with the number of payload bytes actually written. Keep the
reservation live until write completion. The host supplies headers, trailers,
flow control, cancellation and all socket operations.

```rust
use truffledata_grpc::{Decoder, prefix, Error};

let mut decoder = Decoder::new(1024);
let mut scratch = [0; 1024];
let mut header = [0; 5];
prefix(&mut header, 3)?;
assert_eq!(decoder.read(&header, &mut scratch)?, (5, None));
assert_eq!(decoder.read(b"abc", &mut scratch)?, (3, Some(&b"abc"[..])));
decoder.finish()?;
# Ok::<(), Error>(())
```
