//! Serialize columns straight to the caller's final stream. Scratch contains
//! only checked slice descriptors and FlatBuffers metadata, never a body copy.
use super::*;
use flatbuffers::FlatBufferBuilder;

struct Column<'a> {
    kind: u32,
    nullable: bool,
    name: &'a str,
    validity: &'a [u8],
    nulls: usize,
    offsets: &'a [u8],
    data: &'a [u8],
}

fn span(input: &[u8], start: u32, length: usize) -> Result<&[u8], Error> {
    input
        .get(start as usize..)
        .and_then(|s| s.get(..length))
        .ok_or(Invalid)
}

impl<'a> Column<'a> {
    fn read(
        input: &'a [u8],
        entry: &[u8],
        rows: usize,
        budget: &mut usize,
        retained: bool,
    ) -> Result<Self, Error> {
        let kind = word(entry, 0);
        let nullable = match word(entry, 4) {
            0 => false,
            1 => true,
            _ => return Err(Invalid),
        };
        let name_len = word(entry, 12) as usize;
        if name_len > MAX_NAME {
            return Err(Limit);
        }
        let name =
            std::str::from_utf8(span(input, word(entry, 8), name_len)?).map_err(|_| Invalid)?;
        let bitmap = word(entry, 16);
        let bits = if bitmap == ABSENT {
            &[][..]
        } else {
            span(input, bitmap, rows.div_ceil(8))?
        };
        let offsets_start = word(entry, 20);
        let data = span(input, word(entry, 24), word(entry, 28) as usize)?;
        let offsets = match kind {
            UTF8 | BINARY => span(input, offsets_start, (rows + 1) * 4)?,
            BOOL | INT64 | FLOAT64 => {
                let len = if kind == BOOL {
                    rows.div_ceil(8)
                } else {
                    rows * 8
                };
                if offsets_start != ABSENT || data.len() != len {
                    return Err(Invalid);
                }
                &[][..]
            }
            _ => return Err(Unsupported),
        };

        // A directory can refer to the same storage more than once. Charge each
        // traversal before inspecting its contents, even for size-only calls.
        *budget = budget
            .checked_sub(bits.len() + offsets.len() + data.len())
            .ok_or(Limit)?;
        let nulls = null_count(bits, rows);
        if nulls != 0 && !nullable {
            return Err(Invalid);
        }
        let validity = if nulls == 0 { &[][..] } else { bits };
        let data = if offsets.is_empty() {
            data
        } else {
            // An immutable batch was checked on decode. Recheck even its offset
            // ordering and bounds before slicing, but reuse the UTF-8 proof.
            check_variable(
                if retained { BINARY } else { kind },
                validity,
                offsets,
                data,
            )?;
            &data[offset(offsets, 0)..offset(offsets, rows)]
        };
        Ok(Self {
            kind,
            nullable,
            name,
            validity,
            nulls,
            offsets,
            data,
        })
    }

    fn field<'f>(
        &self,
        builder: &mut FlatBufferBuilder<'f>,
    ) -> flatbuffers::WIPOffset<fb::Field<'f>> {
        let name = builder.create_string(self.name);
        let (tag, ty) = match self.kind {
            INT64 => (
                fb::Type::Int,
                fb::Int::create(
                    builder,
                    &fb::IntArgs {
                        bitWidth: 64,
                        is_signed: true,
                    },
                )
                .as_union_value(),
            ),
            FLOAT64 => (
                fb::Type::FloatingPoint,
                fb::FloatingPoint::create(
                    builder,
                    &fb::FloatingPointArgs {
                        precision: fb::Precision::DOUBLE,
                    },
                )
                .as_union_value(),
            ),
            BOOL => (
                fb::Type::Bool,
                fb::Bool::create(builder, &fb::BoolArgs {}).as_union_value(),
            ),
            UTF8 => (
                fb::Type::Utf8,
                fb::Utf8::create(builder, &fb::Utf8Args {}).as_union_value(),
            ),
            BINARY => (
                fb::Type::Binary,
                fb::Binary::create(builder, &fb::BinaryArgs {}).as_union_value(),
            ),
            _ => unreachable!("checked column kind"),
        };
        fb::Field::create(
            builder,
            &fb::FieldArgs {
                name: Some(name),
                nullable: self.nullable,
                type_type: tag,
                type_: Some(ty),
                ..Default::default()
            },
        )
    }

    fn write(&self, rows: usize, out: &mut Sink<'_>) {
        let bits = out.copy(self.validity);
        if let Some(last) = bits.last_mut() {
            *last &= bitmap_mask(rows);
        }
        if !self.offsets.is_empty() {
            let base = offset(self.offsets, 0) as u32;
            if base == 0 {
                out.copy(self.offsets);
            } else {
                let offsets = out.take(self.offsets.len());
                for (i, dst) in offsets.as_chunks_mut::<4>().0.iter_mut().enumerate() {
                    dst.copy_from_slice(&(word(self.offsets, i * 4) - base).to_le_bytes());
                }
            }
        }
        let data = out.copy(self.data);
        if self.kind == BOOL {
            if let Some(last) = data.last_mut() {
                *last &= bitmap_mask(rows);
            }
            for (byte, bits) in data.iter_mut().zip(self.validity) {
                *byte &= *bits;
            }
        } else if self.nulls != 0 {
            // Never export hidden bytes from caller-owned null slots.
            let base = if self.offsets.is_empty() {
                0
            } else {
                offset(self.offsets, 0)
            };
            for (byte, &bits) in self.validity.iter().enumerate() {
                let mut nulls = !bits;
                if byte + 1 == self.validity.len() {
                    nulls &= bitmap_mask(rows);
                }
                while nulls != 0 {
                    let i = byte * 8 + nulls.trailing_zeros() as usize;
                    nulls &= nulls - 1;
                    if self.offsets.is_empty() {
                        data[i * 8..(i + 1) * 8].fill(0);
                    } else {
                        let from = offset(self.offsets, i) - base;
                        let to = offset(self.offsets, i + 1) - base;
                        if from != to {
                            data[from..to].fill(0);
                        }
                    }
                }
            }
        }
    }
}

fn padded(length: usize) -> usize {
    length.next_multiple_of(8)
}

struct Sink<'a> {
    dst: &'a mut [u8],
    used: usize,
}

impl Sink<'_> {
    fn take(&mut self, length: usize) -> &mut [u8] {
        let start = self.used;
        self.used += padded(length);
        self.dst[start + length..self.used].fill(0);
        &mut self.dst[start..start + length]
    }

    fn copy(&mut self, bytes: &[u8]) -> &mut [u8] {
        let target = self.take(bytes.len());
        target.copy_from_slice(bytes);
        target
    }

    fn message(&mut self, header: &[u8]) {
        let prefix = self.take(8);
        prefix[..4].fill(255);
        prefix[4..].copy_from_slice(&(padded(header.len()) as u32).to_le_bytes());
        self.copy(header);
    }
}

/// Returns the exact number of bytes required, leaving output untouched if it
/// is too small. The input can be either an original IPC stream or a packed
/// byte slice with no alignment requirements, addressed by the same directory.
pub fn encode(input: &[u8], directory: &[u8], out: &mut [u8]) -> Result<usize, Error> {
    write_stream(input, directory, out, false)
}

/// Re-serialize a validated IPC batch. Both slices must be unchanged since
/// the successful decode that produced the directory. All spans and offsets
/// are still checked, but UTF-8 in the body is assumed valid. For independent
/// column data or mutable storage, use [encode] instead.
pub fn encode_batch(input: &[u8], directory: &[u8], out: &mut [u8]) -> Result<usize, Error> {
    write_stream(input, directory, out, true)
}

fn write_stream(
    input: &[u8],
    directory: &[u8],
    out: &mut [u8],
    retained: bool,
) -> Result<usize, Error> {
    if input.len() > MAX_INPUT {
        return Err(Limit);
    }
    let header = directory.get(..8).ok_or(Invalid)?;
    let rows = word(header, 0) as usize;
    let count = word(header, 4) as usize;
    let size = check_size(rows, count)?;
    if directory.len() != size {
        return Err(Invalid);
    }
    let entries = &directory[8..];
    let mut budget = MAX_INPUT;
    let mut columns = Vec::with_capacity(count);
    let mut schema_capacity = 64;
    for entry in entries.as_chunks::<DIRECTORY_STRIDE>().0 {
        let column = Column::read(input, entry, rows, &mut budget, retained)?;
        schema_capacity += 96 + column.name.len();
        columns.push(column);
    }

    let mut schema = FlatBufferBuilder::with_capacity(schema_capacity);
    let fields: Vec<_> = columns.iter().map(|c| c.field(&mut schema)).collect();
    let fields = schema.create_vector(&fields);
    let schema_offset = fb::Schema::create(
        &mut schema,
        &fb::SchemaArgs {
            fields: Some(fields),
            ..Default::default()
        },
    );
    let header = ipc::Message::create(
        &mut schema,
        &ipc::MessageArgs {
            version: fb::MetadataVersion::V5,
            header_type: ipc::MessageHeader::Schema,
            header: Some(schema_offset.as_union_value()),
            ..Default::default()
        },
    );
    schema.finish(header, None);

    let mut body_len = 0;
    let mut buffers = Vec::with_capacity(3 * count);
    let mut nodes = Vec::with_capacity(count);
    for c in &columns {
        nodes.push(ipc::FieldNode::new(rows as i64, c.nulls as i64));
        let mut add = |len: usize| {
            buffers.push(fb::Buffer::new(body_len as i64, len as i64));
            body_len += padded(len);
        };
        add(c.validity.len());
        if !c.offsets.is_empty() {
            add(c.offsets.len());
        }
        add(c.data.len());
    }
    let mut batch = FlatBufferBuilder::with_capacity(128 + count * 64);
    let nodes = batch.create_vector(&nodes);
    let buffers = batch.create_vector(&buffers);
    let batch_offset = ipc::RecordBatch::create(
        &mut batch,
        &ipc::RecordBatchArgs {
            length: rows as i64,
            nodes: Some(nodes),
            buffers: Some(buffers),
            ..Default::default()
        },
    );
    let header = ipc::Message::create(
        &mut batch,
        &ipc::MessageArgs {
            version: fb::MetadataVersion::V5,
            header_type: ipc::MessageHeader::RecordBatch,
            header: Some(batch_offset.as_union_value()),
            bodyLength: body_len as i64,
            custom_metadata: None,
        },
    );
    batch.finish(header, None);

    let total = 8
        + padded(schema.finished_data().len())
        + 8
        + padded(batch.finished_data().len())
        + body_len
        + EOS.len();
    if total > MAX_INPUT {
        return Err(Limit);
    }
    if out.len() >= total {
        let mut sink = Sink { dst: out, used: 0 };
        sink.message(schema.finished_data());
        sink.message(batch.finished_data());
        for column in columns {
            column.write(rows, &mut sink);
        }
        sink.copy(&EOS);
        debug_assert_eq!(sink.used, total);
    }
    Ok(total)
}
