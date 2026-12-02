package com.autotrade.news;

/** How far a source is trusted: the institution itself, a checked wire, or the business press. */
public enum Tier {
    /** RBI, SEBI, the US Fed: never wrong about themselves, often minutes behind the wires. */
    OFFICIAL,
    /** Reuters: fast and checked. */
    WIRE,
    /** Indian business press and aggregators: fast, noisy, sometimes wrong. */
    MEDIA
}
