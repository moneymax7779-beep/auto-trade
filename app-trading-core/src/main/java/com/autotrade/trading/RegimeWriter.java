package com.autotrade.trading;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.autotrade.features.regime.RegimeSnapshot;

/**
 * Regime Phase 0 (docs/REGIME-PHASE0.md): writes regime snapshots to trade.regime_snapshot on its own thread, so the
 * session's snapshot thread only ever puts a row on a bounded queue and never waits for the database. Nothing here can
 * stop, slow or change a trading decision: {@link #add} never blocks or throws. A full queue or a failed batch is
 * counted and logged (never silent); {@link #close} drains the queue and reports written / dropped / failed.
 */
final class RegimeWriter implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(RegimeWriter.class);
    static final int CAPACITY = 20_000;                  // a session makes ~375 a traded underlying
    private static final int BATCH = 200;
    private static final Object STOP = new Object();

    private static final String INSERT = "insert into trade.regime_snapshot (session_id, underlying, obs_time, "
            + "data_watermark, session_date, feature_version, features_hash, quality, bars_seen, gap_minutes_60, spot_age_s, option_age_s, "
            + "vix_age_s, er30, er60, adx30, adx60, move30_atr, day_move_atr, rv30, vix, vix_change_open_pct, "
            + "vix_change_prev_close_pts, rv30_vs_vix, prev_day_range_pct, day_range_vs_expected, dte_trading_days, "
            + "minutes_to_expiry_close, expiry_day, straddle_mid, straddle_pct_of_spot, straddle_spread_pct, gex_proxy, "
            + "spot_vs_open_pct, dist_pdh_atr, dist_pdl_atr, dist_vwap_proxy_atr) values "
            + "(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?) on conflict do nothing";
    private static final int QUERY_TIMEOUT_SEC = 30;

    record Row(long sessionId, RegimeSnapshot snapshot) {}

    private final DataSource dataSource;
    private final BlockingQueue<Object> queue;
    private final Thread thread;
    private final AtomicLong written = new AtomicLong();
    private final AtomicLong dropped = new AtomicLong();
    private final AtomicLong failed = new AtomicLong();
    private volatile boolean closed;

    RegimeWriter(DataSource dataSource) {
        this(dataSource, CAPACITY);
    }

    RegimeWriter(DataSource dataSource, int capacity) {
        this.dataSource = dataSource;
        this.queue = new ArrayBlockingQueue<>(capacity);
        this.thread = Thread.ofPlatform().daemon().name("regime-writer").start(this::loop);
    }

    /** Queues one row; never blocks and never throws. A full queue or a closed writer counts the row as dropped. */
    void add(long sessionId, RegimeSnapshot snapshot) {
        if (closed || !queue.offer(new Row(sessionId, snapshot))) {
            if (dropped.incrementAndGet() % 1000 == 1) {
                log.warn("regime snapshot dropped ({} so far): queue full or writer closed", dropped.get());
            }
        }
    }

    /** Rows the database stored (a repeated minute, skipped by the primary key, is not counted). */
    long written() {
        return written.get();
    }

    long dropped() {
        return dropped.get();
    }

    long failed() {
        return failed.get();
    }

    private void loop() {
        List<Row> batch = new ArrayList<>(BATCH);
        while (true) {
            Object first;
            try {
                first = queue.take();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            boolean stop = first == STOP;
            if (!stop) {
                batch.add((Row) first);
            }
            Object next;
            while (batch.size() < BATCH && (next = queue.poll()) != null) {
                if (next == STOP) {
                    stop = true;
                    break;
                }
                batch.add((Row) next);
            }
            write(batch);
            batch.clear();
            if (stop) {
                return;
            }
        }
    }

    private void write(List<Row> batch) {
        if (batch.isEmpty()) {
            return;
        }
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(INSERT)) {
            ps.setQueryTimeout(QUERY_TIMEOUT_SEC);          // a hung insert never keeps a pooled connection for long
            for (Row row : batch) {
                bind(ps, row);
                ps.addBatch();
            }
            int stored = 0;
            for (int count : ps.executeBatch()) {
                stored += count == Statement.SUCCESS_NO_INFO ? 1 : Math.max(0, count);   // a conflict (same minute) = 0
            }
            written.addAndGet(stored);
        } catch (SQLException | RuntimeException e) {
            failed.addAndGet(batch.size());
            log.warn("regime snapshots not saved ({} rows, {} failed so far): {}", batch.size(), failed.get(), e.toString());
        }
    }

    static void bind(PreparedStatement ps, Row row) throws SQLException {
        RegimeSnapshot r = row.snapshot();
        int i = 1;
        ps.setLong(i++, row.sessionId());
        ps.setString(i++, r.underlying());
        ps.setTimestamp(i++, Timestamp.from(r.obsTime()));
        ps.setTimestamp(i++, r.dataWatermark() == null ? null : Timestamp.from(r.dataWatermark()));
        ps.setObject(i++, r.session());
        ps.setString(i++, r.featureVersion());
        ps.setString(i++, r.featuresHash());
        ps.setString(i++, r.quality());
        ps.setInt(i++, r.barsSeen());
        ps.setInt(i++, r.gapMinutes60());
        for (double v : new double[] {r.spotAgeSec(), r.optionAgeSec(), r.vixAgeSec(), r.er30(), r.er60(), r.adx30(),
                r.adx60(), r.move30Atr(), r.dayMoveAtr(), r.rv30(), r.vix(), r.vixChangeOpenPct(), r.vixChangePrevClosePts(),
                r.rv30VsVix(), r.prevDayRangePct(), r.dayRangeVsExpected()}) {
            number(ps, i++, v);
        }
        if (r.dteTradingDays() >= 0) {
            ps.setInt(i++, r.dteTradingDays());
        } else {
            ps.setNull(i++, Types.INTEGER);
        }
        if (r.minutesToExpiryClose() >= 0) {
            ps.setLong(i++, r.minutesToExpiryClose());
        } else {
            ps.setNull(i++, Types.BIGINT);
        }
        if (r.expiryDay() != null) {
            ps.setBoolean(i++, r.expiryDay());
        } else {
            ps.setNull(i++, Types.BOOLEAN);
        }
        for (double v : new double[] {r.straddleMid(), r.straddlePctOfSpot(), r.straddleSpreadPct(), r.gexProxy(),
                r.spotVsOpenPct(), r.distPdhAtr(), r.distPdlAtr(), r.distVwapProxyAtr()}) {
            number(ps, i++, v);
        }
    }

    private static void number(PreparedStatement ps, int index, double v) throws SQLException {
        if (Double.isFinite(v)) {
            ps.setDouble(index, v);
        } else {
            ps.setNull(index, Types.DOUBLE);
        }
    }

    /**
     * Stops taking rows, writes what is queued (up to 60 s in all) and logs the counts. Never waits longer: a writer thread
     * that died or hangs cannot hold up the session's end. Rows still queued after that are counted as dropped.
     */
    @Override
    public void close() {
        closed = true;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        try {
            if (queue.offer(STOP, 60, TimeUnit.SECONDS)) {
                thread.join(Math.max(1, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (thread.isAlive()) {
            thread.interrupt();
            log.warn("regime writer still busy after 60 s; stopped");
        }
        long left = queue.stream().filter(o -> o != STOP).count();   // e.g. an add that raced close(): never silent
        if (left > 0) {
            dropped.addAndGet(left);
            queue.clear();
        }
        log.info("regime snapshots: written {}, dropped {}, failed {}", written.get(), dropped.get(), failed.get());
    }
}
