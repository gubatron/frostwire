/*
 *     Created by Angel Leon (@gubatron)
 *     Copyright (c) 2011-2026, FrostWire(R). All rights reserved.
 *
 *     Licensed under GPL v3. See LICENSE file.
 */

package com.frostwire.gui.components.transfers;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;

/** One retained NSProcessInfo activity. Loaded only on the first busy macOS sample. */
record MacTransferActivity(MemorySegment token) implements TransferSpeedSampler.End {
  // NSActivityUserInitiatedAllowingIdleSystemSleep in NSProcessInfo.h.
  private static final long OPTIONS = 0x00FF_FFFFL & ~(1L << 20);

  private static final SymbolLookup OBJC =
      SymbolLookup.libraryLookup("/usr/lib/libobjc.A.dylib", Arena.global());

  static {
    SymbolLookup.libraryLookup(
        "/System/Library/Frameworks/Foundation.framework/Foundation", Arena.global());
  }

  private static final MethodHandle CLASS =
      bind("objc_getClass", FunctionDescriptor.of(ADDRESS, ADDRESS));
  private static final MethodHandle SELECTOR =
      bind("sel_registerName", FunctionDescriptor.of(ADDRESS, ADDRESS));
  private static final MethodHandle PUSH =
      bind("objc_autoreleasePoolPush", FunctionDescriptor.of(ADDRESS));
  private static final MethodHandle POP =
      bind("objc_autoreleasePoolPop", FunctionDescriptor.ofVoid(ADDRESS));
  private static final MethodHandle RETAIN =
      bind("objc_retain", FunctionDescriptor.of(ADDRESS, ADDRESS));
  private static final MethodHandle RELEASE =
      bind("objc_release", FunctionDescriptor.ofVoid(ADDRESS));

  // Use each method's fixed ABI, including self and _cmd. On arm64 variadic arguments
  // would go on the stack. NSActivityOptions is 64 bits on both arm64 and x86_64.
  private static final MethodHandle GET =
      bind("objc_msgSend", FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS));
  private static final MethodHandle STRING =
      bind("objc_msgSend", FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS, ADDRESS));
  private static final MethodHandle BEGIN =
      bind("objc_msgSend", FunctionDescriptor.of(ADDRESS, ADDRESS, ADDRESS, JAVA_LONG, ADDRESS));
  private static final MethodHandle END =
      bind("objc_msgSend", FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, ADDRESS));

  private static MethodHandle bind(String name, FunctionDescriptor descriptor) {
    return Linker.nativeLinker().downcallHandle(OBJC.find(name).orElseThrow(), descriptor);
  }

  private static MemorySegment processInfo(Arena arena) throws Throwable {
    MemorySegment cls = (MemorySegment) CLASS.invokeExact(arena.allocateFrom("NSProcessInfo"));
    MemorySegment sel = (MemorySegment) SELECTOR.invokeExact(arena.allocateFrom("processInfo"));
    return (MemorySegment) GET.invokeExact(cls, sel);
  }

  static MacTransferActivity begin() throws Throwable {
    MemorySegment pool = (MemorySegment) PUSH.invokeExact();
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment cls = (MemorySegment) CLASS.invokeExact(arena.allocateFrom("NSString"));
      MemorySegment string =
          (MemorySegment) SELECTOR.invokeExact(arena.allocateFrom("stringWithUTF8String:"));
      MemorySegment reason =
          (MemorySegment)
              STRING.invokeExact(cls, string, arena.allocateFrom("FrostWire transfers"));
      if (reason.equals(MemorySegment.NULL)) {
        throw new IllegalStateException("Could not create the activity reason");
      }
      MemorySegment begin =
          (MemorySegment)
              SELECTOR.invokeExact(arena.allocateFrom("beginActivityWithOptions:reason:"));
      MemorySegment activity =
          (MemorySegment) BEGIN.invokeExact(processInfo(arena), begin, OPTIONS, reason);
      if (activity.equals(MemorySegment.NULL)) {
        throw new IllegalStateException("NSProcessInfo returned no activity");
      }
      return new MacTransferActivity((MemorySegment) RETAIN.invokeExact(activity));
    } finally {
      POP.invokeExact(pool);
    }
  }

  /** Ends the activity and balances the retain that kept it alive across samples. */
  @Override
  public void end() throws Throwable {
    MemorySegment pool = (MemorySegment) PUSH.invokeExact();
    try (Arena arena = Arena.ofConfined()) {
      MemorySegment end = (MemorySegment) SELECTOR.invokeExact(arena.allocateFrom("endActivity:"));
      END.invokeExact(processInfo(arena), end, token);
    } finally {
      RELEASE.invokeExact(token);
      POP.invokeExact(pool);
    }
  }
}
