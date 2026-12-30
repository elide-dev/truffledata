// Appended to held.rs inside the staged static library only. One replay per
// Native Image process. Build a common reference before allocating live wires.
#[unsafe(no_mangle)]
pub extern "C" fn td_held(reader: i32, step: i32) -> i32 {
    if !(0..=3).contains(&reader) || !matches!(step, 8 | 32 | 1821) {
        return -1;
    }
    let wire = std::fs::read("inputs/large-1821").unwrap();
    assert_eq!(wire.len(), 1821);
    let expected = reference(&wire, wire.len());
    assert_eq!((expected.status, expected.fields.len()), (302, 65));
    let wires = vec![wire.clone(); 4096];
    let step = step as usize;
    match reader {
        0 => measure("td-owning", &wires, step, &expected, owning, verify),
        1 => measure("td-detached", &wires, step, &expected, detached, verify),
        2 => measure(
            "httparse-u16",
            &wires,
            step,
            &expected,
            reference,
            |h, w, target| {
                assert_eq!(h.wire.as_ptr(), w.as_ptr());
                assert_eq!(h, target);
            },
        ),
        3 => measure("td-packed", &wires, step, &expected, packed, verify),
        _ => unreachable!(),
    }
    wires.len() as i32
}
