#[derive(rkyv::Archive, rkyv::Serialize)]
pub struct Record {
    pub id: i64,
    pub values: Vec<u32>,
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn java_fixture_is_upstream_encoding() {
        let bytes = rkyv::to_bytes::<rkyv::rancor::Failure>(&Record {
            id: 77,
            values: vec![0x10203040, u32::MAX],
        })
        .unwrap();
        assert_eq!(
            &bytes[..],
            &[
                64, 48, 32, 16, 255, 255, 255, 255, 77, 0, 0, 0, 0, 0, 0, 0, 240, 255, 255, 255, 2,
                0, 0, 0
            ]
        );
    }
}
