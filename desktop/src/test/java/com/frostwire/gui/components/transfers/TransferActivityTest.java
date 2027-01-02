/*
 *     Created by Angel Leon (@gubatron)
 *     Copyright (c) 2011-2026, FrostWire(R). All rights reserved.
 *
 *     Licensed under GPL v3. See LICENSE file.
 */

package com.frostwire.gui.components.transfers;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_LONG;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

class TransferActivityTest {
  private int begins;
  private int ends;
  private final TransferSpeedSampler.TorrentActivity torrent =
      new TransferSpeedSampler.TorrentActivity();
  private final TransferSpeedSampler.Activity activity =
      new TransferSpeedSampler.Activity(
          () -> {
            begins++;
            return () -> ends++;
          });

  private void sample(long seconds, long down, long up) {
    sample(seconds, down, up, 0);
  }

  private void sample(long seconds, long down, long up, long sent) {
    activity.sample(torrent.sample(sent, down, up), () -> 0, TimeUnit.SECONDS.toNanos(seconds));
  }

  @Test
  void idleSeedsHaveNoPayloadAndDoNotBeginAnActivity() {
    sample(0, 0, 0);
    sample(120, 0, 0);
    activity.shutdown();
    assertEquals(0, begins);
    assertEquals(0, ends);
  }

  @Test
  void finishedPartialTorrentKeepsActivityWhileOnlySentBytesAdvance() {
    sample(0, 0, 0, 900);
    sample(1, 0, 0, 100); // counter reset
    assertEquals(0, begins);
    sample(2, 0, 0, 101);
    assertEquals(1, begins);
    sample(61, 0, 0, 102);
    sample(120, 0, 0, 102);
    assertEquals(0, ends);
    sample(121, 0, 0, 102);
    assertEquals(1, ends);
  }

  @Test
  void aShortPauseAndAChangeOfDirectionKeepTheSameActivity() {
    sample(0, 1, 0);
    assertEquals(1, begins);
    sample(30, 0, 0);
    sample(40, 0, 1);
    sample(99, 0, 0);
    assertEquals(1, begins);
    assertEquals(0, ends);
    sample(100, 0, 0);
    sample(101, 0, 0);
    assertEquals(1, ends);
  }

  @Test
  void uploadAloneBeginsAndShutdownWinsOverALateSample() {
    sample(0, 0, 1);
    assertEquals(1, begins);
    activity.shutdown();
    sample(1, 0, 1);
    activity.shutdown();
    assertEquals(1, begins);
    assertEquals(1, ends);
  }

  @Test
  void webDownloadCanRestartAfterIdle() {
    activity.sample(false, () -> 1, 0);
    sample(60, 0, 0);
    assertEquals(1, ends);
    sample(61, 1, 0);
    assertEquals(2, begins);
    activity.shutdown();
    assertEquals(2, ends);
  }

  @Test
  void failedNativeBindingIsNotRetried() {
    TransferSpeedSampler.Activity unavailable =
        new TransferSpeedSampler.Activity(
            () -> {
              begins++;
              throw new UnsatisfiedLinkError("unavailable");
            });
    unavailable.sample(true, () -> 0, 0);
    unavailable.sample(true, () -> 0, 1);
    unavailable.shutdown();
    assertEquals(1, begins);
  }

  @Test
  @EnabledOnOs(OS.MAC)
  void foundationMarksTheUserActivityEndedOnlyAfterEndActivity() throws Throwable {
    try (Arena arena = Arena.ofConfined()) {
      var objc = SymbolLookup.libraryLookup("/usr/lib/libobjc.A.dylib", arena);
      var retain = bind(objc, "objc_retain", FunctionDescriptor.of(ADDRESS, ADDRESS));
      var release = bind(objc, "objc_release", FunctionDescriptor.ofVoid(ADDRESS));
      MacTransferActivity real = MacTransferActivity.begin();
      // Keep Foundation's assertion alive so deallocation cannot stand in for endActivity:.
      MemorySegment token = (MemorySegment) retain.invokeExact(real.token());
      try {
        MemorySegment ended;
        try {
          var options = field(objc, arena, token, "_options", JAVA_LONG.byteSize());
          ended = field(objc, arena, token, "_ended", JAVA_BYTE.byteSize());
          assertEquals(0xEFFFFFL, options.get(JAVA_LONG, 0));
          assertEquals(0, ended.get(JAVA_BYTE, 0));
        } finally {
          real.end();
        }
        assertEquals(1, ended.get(JAVA_BYTE, 0));
      } finally {
        release.invokeExact(token);
      }
    }
  }

  // This activity allows idle sleep, so pmset has no sleep assertion to report. Look up
  // Foundation's private assertion fields by name at runtime, never by a fixed offset.
  private static MemorySegment field(
      SymbolLookup objc, Arena arena, MemorySegment token, String name, long size)
      throws Throwable {
    var type = bind(objc, "object_getClass", FunctionDescriptor.of(ADDRESS, ADDRESS));
    var find =
        bind(objc, "class_getInstanceVariable", FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS));
    var offset = bind(objc, "ivar_getOffset", FunctionDescriptor.of(JAVA_LONG, ADDRESS));
    MemorySegment cls = (MemorySegment) type.invokeExact(token);
    MemorySegment ivar = (MemorySegment) find.invokeExact(cls, arena.allocateFrom(name));
    assumeFalse(ivar.equals(MemorySegment.NULL), "this macOS has no activity field " + name);
    long start = (long) offset.invokeExact(ivar);
    return token.reinterpret(start + size).asSlice(start, size);
  }

  private static MethodHandle bind(SymbolLookup objc, String name, FunctionDescriptor descriptor) {
    return Linker.nativeLinker().downcallHandle(objc.find(name).orElseThrow(), descriptor);
  }
}
