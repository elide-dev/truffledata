package dev.elide.truffledata.bench.plans;

import dev.elide.truffledata.bebop.*;

public final class BebopContract {
  public static final BebopSchema SCHEMA =
      BebopSchema.builder()
          .struct("Record", new BebopSchema.Field("id", BebopType.Scalar.INT64))
          .build();
  public static final BebopProfile PROFILE = BebopProfile.GENERAL;
  public static final BebopLimits LIMITS = BebopLimits.DEFAULT;
}
