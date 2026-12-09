package org.agentos.hardware;
/** Tests install their own pipes on the broker. */
final class PipeSink { static HardwareBroker.Pipe create() { throw new IllegalStateException("tests set HardwareBroker.pipes"); } }
