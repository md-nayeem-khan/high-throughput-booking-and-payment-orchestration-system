package com.booking.orchestration.common.datasource;

/** Whether the code running on this thread asked for a replica ({@link ReplicaRead}), and how. */
final class ReplicaReads {

  enum Mode {
    /** The primary. */
    NONE,
    /** A replica that has the caller's recent writes. */
    OWN_WRITES,
    /** Any replica within max-lag. */
    ANY
  }

  private static final ThreadLocal<Mode> MODE = new ThreadLocal<>();

  private ReplicaReads() {}

  static Mode current() {
    var mode = MODE.get();
    return mode == null ? Mode.NONE : mode;
  }

  /**
   * @return the mode before, for {@link #exit}
   */
  static Mode enter(Mode mode) {
    var before = current();
    MODE.set(mode);
    return before;
  }

  static void exit(Mode before) {
    if (before == Mode.NONE) {
      MODE.remove();
    } else {
      MODE.set(before);
    }
  }
}
