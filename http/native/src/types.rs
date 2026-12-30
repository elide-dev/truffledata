use super::{Field, Head, Line};
use http::{Request, Response, Version};

impl<F: AsRef<[Field]>> Head<'_, F> {
    pub fn version(&self) -> Version {
        if self.minor == 0 {
            Version::HTTP_10
        } else {
            Version::HTTP_11
        }
    }
}

/// These adapters copy fields into owned HTTP values. Keep Head for original
/// casing, field interleaving, reason phrase and exact target spelling.
#[derive(Debug)]
pub enum ConversionError {
    WrongKind,
    Invalid(http::Error),
}
impl<F: AsRef<[Field]>> TryFrom<&Head<'_, F>> for Request<()> {
    type Error = ConversionError;
    fn try_from(head: &Head<'_, F>) -> Result<Self, Self::Error> {
        let Line::Request { method, target } = head.line() else {
            return Err(ConversionError::WrongKind);
        };
        let mut builder = Request::builder()
            .version(head.version())
            .method(method)
            .uri(target);
        for (name, value) in head.fields() {
            builder = builder.header(name, value);
        }
        builder.body(()).map_err(ConversionError::Invalid)
    }
}
impl<F: AsRef<[Field]>> TryFrom<&Head<'_, F>> for Response<()> {
    type Error = ConversionError;
    fn try_from(head: &Head<'_, F>) -> Result<Self, Self::Error> {
        let Line::Response { status, .. } = head.line() else {
            return Err(ConversionError::WrongKind);
        };
        let mut builder = Response::builder().version(head.version()).status(status);
        for (name, value) in head.fields() {
            builder = builder.header(name, value);
        }
        builder.body(()).map_err(ConversionError::Invalid)
    }
}

/// A common read-only shape for indexed bytes and already-decoded requests or
/// responses. HTTP/2 headers arrive here after the transport has decoded HPACK.
pub trait Message {
    fn line(&self) -> Line<'_>;
    fn version(&self) -> Version;
    fn fields(&self) -> impl Iterator<Item = (&[u8], &[u8])>;
}
impl<F: AsRef<[Field]>> Message for Head<'_, F> {
    fn line(&self) -> Line<'_> {
        Head::line(self)
    }
    fn version(&self) -> Version {
        self.version()
    }
    fn fields(&self) -> impl Iterator<Item = (&[u8], &[u8])> {
        Head::fields(self)
    }
}
impl<T> Message for Request<T> {
    fn line(&self) -> Line<'_> {
        // A typed URI may have normalized or lost its original target form.
        let target = self
            .uri()
            .path_and_query()
            .map(|v| v.as_str())
            .or_else(|| self.uri().authority().map(|a| a.as_str()))
            .unwrap_or("");
        Line::Request {
            method: self.method().as_str().as_bytes(),
            target: target.as_bytes(),
        }
    }
    fn version(&self) -> Version {
        Request::version(self)
    }
    fn fields(&self) -> impl Iterator<Item = (&[u8], &[u8])> {
        self.headers()
            .iter()
            .map(|(n, v)| (n.as_str().as_bytes(), v.as_bytes()))
    }
}
impl<T> Message for Response<T> {
    fn line(&self) -> Line<'_> {
        Line::Response {
            status: self.status().as_u16(),
            reason: b"",
        }
    }
    fn version(&self) -> Version {
        Response::version(self)
    }
    fn fields(&self) -> impl Iterator<Item = (&[u8], &[u8])> {
        self.headers()
            .iter()
            .map(|(n, v)| (n.as_str().as_bytes(), v.as_bytes()))
    }
}

#[test]
fn typed_messages() {
    let req = Request::builder()
        .version(Version::HTTP_2)
        .uri("https://example.org/a?q=b")
        .header("x", "a")
        .header("x", "b")
        .body(())
        .unwrap();
    assert_eq!(
        req.line(),
        Line::Request {
            method: b"GET",
            target: b"/a?q=b"
        }
    );
    assert_eq!(req.fields().count(), 2);
    assert_eq!(Message::version(&req), Version::HTTP_2);
    let reply = Response::builder().status(404).body(()).unwrap();
    assert_eq!(
        reply.line(),
        Line::Response {
            status: 404,
            reason: b""
        }
    );
}
