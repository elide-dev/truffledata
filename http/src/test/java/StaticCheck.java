import dev.elide.truffledata.http.HttpParser;

class StaticCheck {
  public static void main(String[] args) {
    Check.verify(HttpParser.linked());
  }
}
