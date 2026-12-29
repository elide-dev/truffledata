"""Extract the HTTP benchmark's Rust baselines from local Git objects."""

import argparse
from pathlib import Path
import subprocess

SRC = Path(__file__).resolve().parent / "src"
PARSER = "crates/bemo/src/http/parse.rs"
INCREMENTAL = "2ededf52bd2ee34c74bf8a79650159129885de1e"  # v0.8.0
REPARSE = "dec2571b8a28fee7c781c52e35f2d9523ff07b89"  # before PR 10
DATA = "5e6036e6ecf986a304b86822db00a82e026b176a"  # PR 124


def source(repo, rev, path):
    return subprocess.check_output(
        ["git", "-C", repo, "show", "--end-of-options", f"{rev}:{path}"], text=True
    )


def head_parser(s):
    """Keep the head algorithm separate from buffer and transport ownership."""
    return (
        s[s.index("/// Request method") : s.index("/// A parsed request")]
        + s[s.index("fn range(") : s.index("impl ParseError")]
        + "#[derive(Debug)]"
        + s[s.index("struct Head {") : s.index("fn parse_content_length")]
    )


def with_crlf_checks(code):
    """Match the reference's strict line endings on the historical Bemo parser."""
    for marker, check in (
        (
            "let mut headers = Vec::new();",
            r'line_len < 2 || &src[line_len - 2..line_len] != b"\r\n"',
        ),
        (
            "sink(HeaderSpan {",
            r'len < 2 || &src[cursor + len - 2..cursor + len] != b"\r\n"',
        ),
        (
            "cursor += len;\n        break;",
            r'len != 2 || &src[cursor..cursor + len] != b"\r\n"',
        ),
    ):
        if code.count(marker) != 1:
            raise ValueError(f"Unexpected baseline at {marker!r}")
        code = code.replace(
            marker, f"if {check} {{ return Err(ParseError::BadRequest); }}\n{marker}"
        )
    return code


def write_parser(name, code, incremental):
    state = "let mut state = HeadProgress::default();" if incremental else ""
    parse = "state.parse" if incremental else "parse_head"
    runner = f"""
pub fn run<const CHECK: bool>(b: &[u8], step: usize) -> super::Summary {{
    {state}
    let mut end = step.min(b.len());
    loop {{
        match {parse}(std::hint::black_box(&b[..end])).unwrap() {{
            Status::Partial => {{
                assert!(end < b.len());
                end = (end + step).min(b.len());
            }}
            Status::Complete(h) => {{
                std::hint::black_box(&h);
                if !CHECK {{ return super::Summary::default(); }}
                return super::Summary(
                    h.len, h.method as u8, h.method_span, h.path, h.version, h.keep_alive,
                    h.headers.into_iter().map(|v| (v.name, v.value)).collect(),
                );
            }}
        }}
    }}
}}
"""
    for swap in (False, True):
        dep = "n24" if incremental != swap else "n25"
        filename = f"{name}_swap.rs" if swap else f"{name}.rs"
        imports = f"""use {dep} as ntex_httparse;
use std::ops::Range;
use ntex_httparse::{{Header, HeaderParsed, Request as HeadParser, SlicePos, Status}};
const MAX_HEADERS: usize = 100;
const MAX_HEAD_BYTES: usize = 16384;
"""
        (SRC / filename).write_text(imports + code + runner)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("bemo", help="Local Bemo repository")
    parser.add_argument(
        "--reference",
        nargs=3,
        metavar=("REPO", "REV", "PATH"),
        help="Use a compatible parse_head implementation from a trusted Git revision",
    )
    args = parser.parse_args()
    incremental = head_parser(source(args.bemo, INCREMENTAL, PARSER))
    if args.reference:
        reparse = head_parser(source(*args.reference))
    else:
        reparse = with_crlf_checks(head_parser(source(args.bemo, REPARSE, PARSER)))
    abi = source(args.bemo, DATA, "crates/bemo/src/abi/http.rs")
    data = abi[
        abi.index("pub unsafe fn bemo_http2_data_header") : abi.index(
            "// Address alignment"
        )
    ]
    (SRC / "data.rs").write_text(
        data.replace(
            "use crate::http::h2::{DATA, END_STREAM};",
            "const DATA:u8=0;const END_STREAM:u8=1;",
        )
    )
    write_parser("incremental", incremental, True)
    write_parser("reparse", reparse, False)


if __name__ == "__main__":
    main()
