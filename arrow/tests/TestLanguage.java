package dev.elide.truffledata.arrow.tests;

import com.oracle.truffle.api.*;
import com.oracle.truffle.api.nodes.RootNode;

@TruffleLanguage.Registration(id = "arrow-test", name = "Arrow acceptance", version = "1")
public final class TestLanguage extends TruffleLanguage<Object> {
  private static final LanguageReference<TestLanguage> REFERENCE =
      LanguageReference.create(TestLanguage.class);

  static TestLanguage current() {
    return REFERENCE.get(null);
  }

  @Override
  protected Object createContext(Env env) {
    return new Object();
  }

  @Override
  protected CallTarget parse(ParsingRequest request) {
    return RootNode.createConstantNode(true).getCallTarget();
  }
}
