/*
 *     Created by Angel Leon (@gubatron)
 *     Copyright (c) 2011-2026, FrostWire(R). All rights reserved.
 *
 *     Licensed under GPL v3. See LICENSE file.
 */

package com.limegroup.gnutella.gui.tables;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.image.BufferedImage;
import java.io.File;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import javax.swing.Icon;
import javax.swing.ImageIcon;
import javax.swing.JLabel;
import javax.swing.SwingUtilities;
import org.junit.jupiter.api.Test;

class AbstractActionsRendererTest {

  @Test
  void shareChecksOffTheEdtAndReturnsToItOnceForTwoClicks() throws Exception {
    File file = new File("song.mp3");
    CountDownLatch checking = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    AtomicBoolean checkedOnEdt = new AtomicBoolean();
    AtomicInteger checks = new AtomicInteger();
    AtomicInteger shares = new AtomicInteger();
    Supplier<CompletableFuture<Void>> click =
        () ->
            AbstractActionsRenderer.shareIfInactive(
                file,
                candidate -> {
                  checks.incrementAndGet();
                  checkedOnEdt.set(SwingUtilities.isEventDispatchThread());
                  checking.countDown();
                  assertSame(file, candidate);
                  try {
                    assertTrue(release.await(30, SECONDS));
                  } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                  }
                  return false;
                },
                clicked -> {
                  assertTrue(SwingUtilities.isEventDispatchThread());
                  assertSame(file, clicked);
                  shares.incrementAndGet();
                  return CompletableFuture.completedFuture(null);
                });

    var first = CompletableFuture.supplyAsync(click, SwingUtilities::invokeLater);
    CompletableFuture<Void> second;
    try {
      assertTrue(checking.await(10, SECONDS));
      assertFalse(checkedOnEdt.get());
      // The EDT can handle another click while the first check is still blocked.
      second = CompletableFuture.supplyAsync(click, SwingUtilities::invokeLater).get(10, SECONDS);
      assertEquals(0, shares.get());
    } finally {
      release.countDown();
    }
    CompletableFuture.allOf(first.get(10, SECONDS), second).get(10, SECONDS);
    assertEquals(1, checks.get());
    assertEquals(1, shares.get());
  }

  @Test
  void repeatClickWaitsForTheShareToFinishAndCancellationAllowsRetry() throws Exception {
    File file = new File("pending.mp3");
    AtomicInteger shares = new AtomicInteger();
    CompletableFuture<Void> pending = new CompletableFuture<>();
    CountDownLatch started = new CountDownLatch(1);
    Supplier<CompletableFuture<Void>> click =
        () ->
            AbstractActionsRenderer.shareIfInactive(
                file,
                candidate -> false,
                clicked -> {
                  if (shares.incrementAndGet() == 1) {
                    started.countDown();
                    return pending;
                  }
                  return CompletableFuture.completedFuture(null);
                });

    var first = CompletableFuture.supplyAsync(click, SwingUtilities::invokeLater).get(10, SECONDS);
    assertTrue(started.await(10, SECONDS));
    // Let the EDT return from starting the asynchronous share before clicking again.
    SwingUtilities.invokeAndWait(() -> {});
    CompletableFuture.supplyAsync(click, SwingUtilities::invokeLater)
        .get(10, SECONDS)
        .get(10, SECONDS);
    assertEquals(1, shares.get());
    assertFalse(first.isDone());

    pending.complete(null); // user declined
    first.get(10, SECONDS);
    CompletableFuture.supplyAsync(click, SwingUtilities::invokeLater)
        .get(10, SECONDS)
        .get(10, SECONDS);
    assertEquals(2, shares.get());
  }

  @Test
  void anActiveFileNeverReachesThePermissionPrompt() throws Exception {
    AtomicInteger shares = new AtomicInteger();
    CompletableFuture.supplyAsync(
            () ->
                AbstractActionsRenderer.shareIfInactive(
                    new File("active.mp3"),
                    file -> true,
                    file -> {
                      shares.incrementAndGet();
                      return CompletableFuture.completedFuture(null);
                    }),
            SwingUtilities::invokeLater)
        .get(10, SECONDS)
        .get(10, SECONDS);
    assertEquals(0, shares.get());
  }

  /** Counts Component.hide(), which updates the native cursor on Windows. */
  private static final class CountingLabel extends JLabel {
    final AtomicInteger hides = new AtomicInteger();

    @Override
    @SuppressWarnings("deprecation")
    public void hide() {
      hides.incrementAndGet();
      super.hide();
    }
  }

  /**
   * Rows that can't play or download used to hide those labels, so painting a table with mixed rows
   * hid and showed them once per row (Icebase #5e0086bf886b).
   */
  @Test
  void actionsThatDoNotApplyClearTheIconWithoutHidingTheLabel() throws Exception {
    Icon icon = new ImageIcon(new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB));
    SwingUtilities.invokeAndWait(
        () -> {
          CountingLabel label = new CountingLabel();
          for (int row = 0; row < 10; row++) {
            boolean applies = row % 2 == 0;
            AbstractActionsRenderer.showAction(label, applies, icon);
            if (applies) {
              assertSame(icon, label.getIcon());
            } else {
              assertNull(label.getIcon());
            }
            assertTrue(label.isVisible());
          }
          assertTrue(label.hides.get() == 0, "hide() ran " + label.hides.get() + " times");
        });
  }
}
