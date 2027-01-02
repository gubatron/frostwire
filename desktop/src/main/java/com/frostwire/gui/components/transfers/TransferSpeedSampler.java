/*
 *     Created by Angel Leon (@gubatron)
 *     Copyright (c) 2011-2026, FrostWire(R). All rights reserved.
 *
 *     Licensed under GPL v3. See LICENSE file.
 */

package com.frostwire.gui.components.transfers;

import com.frostwire.bittorrent.BTDownload;
import com.frostwire.transfers.speed.SpeedHistoryRegistry;
import com.frostwire.transfers.speed.TransferSpeedHistory;
import com.frostwire.util.Logger;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.DoubleSupplier;

/**
 * Records the speed history of every torrent from the moment it is added, whether or not the
 * transfer detail pane is open: a daemon thread reads each tracked torrent's byte counters, rates
 * and state once a second (cached libtorrent status, so no native round trip) into a {@link
 * SpeedHistoryRegistry}. A removed torrent is untracked and its history freed. History lives in
 * memory only. Thread-safe; nothing here runs on the EDT.
 */
public final class TransferSpeedSampler {
  private static final Logger LOG = Logger.getLogger(TransferSpeedSampler.class);
  private static final long PERIOD_MILLIS = 1000;
  private static final TransferSpeedSampler INSTANCE = new TransferSpeedSampler();

  private final SpeedHistoryRegistry<BTDownload> registry = new SpeedHistoryRegistry<>();
  private final Map<BTDownload, TorrentActivity> tracked = new ConcurrentHashMap<>();
  private volatile ScheduledExecutorService executor;

  // A lambda, so that only a busy Mac loads the class.
  private final Activity activity = new Activity(() -> MacTransferActivity.begin());
  private volatile DoubleSupplier webDownloadRate;

  private TransferSpeedSampler() {}

  /** Includes web transfers in the macOS activity decision even when there are no torrents. */
  public void monitorWebDownloads(DoubleSupplier rate) {
    webDownloadRate = rate;
    ensureStarted();
  }

  /** Stops sampling and releases any outstanding activity on the shutdown thread. */
  public void shutdown() {
    ScheduledExecutorService service = executor;
    if (service != null) {
      service.shutdown();
    }
    activity.shutdown();
  }

  /**
   * The app's sampler.
   *
   * @return the shared instance
   */
  public static TransferSpeedSampler instance() {
    return INSTANCE;
  }

  /**
   * Starts recording a torrent, starting the sampling thread if needed.
   *
   * @param dl the torrent; null is ignored
   */
  public void track(BTDownload dl) {
    if (dl == null) {
      return;
    }
    tracked.computeIfAbsent(dl, ignored -> new TorrentActivity());
    ensureStarted();
  }

  /**
   * Stops recording a removed torrent and frees its history.
   *
   * @param dl the torrent; null is ignored
   */
  public void untrack(BTDownload dl) {
    if (dl == null) {
      return;
    }
    tracked.remove(dl);
    registry.remove(dl);
  }

  /**
   * The history of a torrent, for the speed graph.
   *
   * @param dl the torrent
   * @return its history, or null when it is not tracked or not sampled yet
   */
  public TransferSpeedHistory history(BTDownload dl) {
    return registry.get(dl);
  }

  private void ensureStarted() {
    if (executor != null) {
      return;
    }
    synchronized (this) {
      if (executor != null) {
        return;
      }
      ScheduledExecutorService ses =
          Executors.newSingleThreadScheduledExecutor(
              r -> {
                Thread t = new Thread(r, "TransferSpeedSampler");
                t.setDaemon(true);
                t.setPriority(Thread.MIN_PRIORITY);
                return t;
              });
      ses.scheduleAtFixedRate(this::sampleAll, 0, PERIOD_MILLIS, TimeUnit.MILLISECONDS);
      executor = ses;
    }
  }

  private void sampleAll() {
    long now = System.currentTimeMillis();
    boolean busy = false;
    for (var entry : tracked.entrySet()) {
      BTDownload dl = entry.getKey();
      try {
        long download = dl.getDownloadSpeed();
        long upload = dl.getUploadSpeed();
        long sent = dl.getTotalBytesSent();
        busy |= entry.getValue().sample(sent, download, upload);
        registry.observe(
            dl, now, dl.getTotalBytesReceived(), sent, download, upload, dl.getState());
      } catch (Throwable t) {
        // One torrent going away mid-read must not stop the others, nor the timer.
        LOG.debug("speed sample failed: " + t.getMessage());
      }
    }
    DoubleSupplier web = webDownloadRate;
    if (web != null) {
      activity.sample(busy, web, System.nanoTime());
    }
  }

  // A finished partial torrent can still upload while its reported rate is zero.
  // Only the sampler thread updates this baseline, which goes away on untrack.
  static final class TorrentActivity {
    private long previous = -1;

    boolean sample(long sent, long downloadRate, long uploadRate) {
      boolean increased = previous >= 0 && sent > previous;
      previous = sent;
      return downloadRate > 0 || uploadRate > 0 || increased;
    }
  }

  interface Begin {
    End begin() throws Throwable;
  }

  interface End {
    void end() throws Throwable;
  }

  /** Serializes the sampler with shutdown, including a sample already in progress. */
  static final class Activity {
    private final Begin begin;
    private End held;
    private long lastBusy;
    private boolean stopped;

    Activity(Begin begin) {
      this.begin = begin;
    }

    synchronized void sample(boolean busy, DoubleSupplier web, long now) {
      if (stopped) {
        return;
      }
      try {
        if (busy || web.getAsDouble() > 0) {
          lastBusy = now;
          if (held == null) {
            held = begin.begin();
          }
        } else if (now - lastBusy >= TimeUnit.MINUTES.toNanos(1)) {
          release();
        }
      } catch (Throwable failure) {
        stop(failure);
      }
    }

    synchronized void shutdown() {
      stop(null);
    }

    private void release() throws Throwable {
      End current = held;
      held = null;
      if (current != null) {
        current.end();
      }
    }

    private void stop(Throwable failure) {
      stopped = true;
      try {
        release();
      } catch (Throwable endFailure) {
        if (failure == null) {
          failure = endFailure;
        } else {
          failure.addSuppressed(endFailure);
        }
      }
      if (failure != null) {
        LOG.warn("Could not manage the macOS transfer activity", failure);
      }
    }
  }
}
