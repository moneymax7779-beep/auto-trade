package com.autotrade.news;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;

import org.junit.jupiter.api.Test;

class FeedParserTest {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    private static List<FeedItem> parse(String xml) {
        return FeedParser.parse(xml.getBytes(StandardCharsets.UTF_8), IST);
    }

    @Test
    void rssItemsWithCdataHtmlAndEveryDateForm() {
        String xml = "﻿<?xml version=\"1.0\"?><rss><channel><title>t</title><link>https://site</link>"
                + "<item><title><![CDATA[RBI keeps <b>repo rate</b> unchanged]]></title><link><![CDATA[https://a/1]]></link>"
                + "<pubDate><![CDATA[Wed, 02 Dec 2026 19:56:27 +0530]]></pubDate><description><![CDATA[<p>Hi &amp; bye</p>]]>"
                + "</description></item>"
                + "<item><title>Fed</title><link>https://a/2</link><pubDate>Tue, 1 Dec 2026 21:00:00 GMT</pubDate></item>"
                + "<item><title>RBI local</title><link>https://a/3</link><pubDate>Wed, 02 Dec 2026 19:55:00</pubDate></item>"
                + "<item><title>SEBI day only</title><link>https://a/4</link><pubDate>02 Dec, 2026 +0530</pubDate></item>"
                + "<item><title>no link</title></item>"
                + "<item><title>bad link</title><link>javascript:alert(1)</link></item>"
                + "</channel></rss>";
        List<FeedItem> items = parse(xml);
        assertThat(items).extracting(FeedItem::link).containsExactly("https://a/1", "https://a/2", "https://a/3", "https://a/4");
        assertThat(items.get(0).title()).isEqualTo("RBI keeps repo rate unchanged");
        assertThat(items.get(0).summary()).isEqualTo("Hi & bye");
        assertThat(items.get(0).published()).isEqualTo(Instant.parse("2026-12-02T14:26:27Z"));
        assertThat(items.get(1).published()).isEqualTo(Instant.parse("2026-12-01T21:00:00Z"));
        assertThat(items.get(2).published()).as("no zone: the source's (IST)").isEqualTo(Instant.parse("2026-12-02T14:25:00Z"));
        assertThat(items.get(3).published()).as("a day only is no time").isNull();
    }

    @Test
    void atomEntriesUseTheAlternateLink() {
        String xml = "<feed xmlns=\"http://www.w3.org/2005/Atom\"><title>x</title><entry><title>Atom one</title>"
                + "<link rel=\"self\" href=\"https://a/self\"/><link rel=\"alternate\" href=\"https://a/alt\"/>"
                + "<updated>2026-12-02T10:00:00Z</updated><summary>s</summary></entry></feed>";
        List<FeedItem> items = parse(xml);
        assertThat(items).singleElement().satisfies(i -> {
            assertThat(i.link()).isEqualTo("https://a/alt");
            assertThat(i.published()).isEqualTo(Instant.parse("2026-12-02T10:00:00Z"));
        });
    }

    @Test
    void externalEntitiesAreNeverRead() {
        String xml = "<?xml version=\"1.0\"?><!DOCTYPE rss [<!ENTITY x SYSTEM \"file:///etc/passwd\">]>"
                + "<rss><channel><item><title>&x;</title><link>https://a/1</link></item></channel></rss>";
        try {
            assertThat(parse(xml)).allSatisfy(i -> assertThat(i.title()).doesNotContain("root"));
        } catch (IllegalArgumentException refused) {
            assertThat(refused).hasMessageContaining("not a readable feed");
        }
    }

    @Test
    void aFeedWithADoctypeAndHtmlEntitiesReads() {
        String xml = "<?xml version=\"1.0\"?><!DOCTYPE rss PUBLIC \"-//Netscape//DTD RSS 0.91//EN\" \"x.dtd\">"
                + "<rss><channel><item><title>RBI&nbsp;keeps rate</title><link>https://a/1</link></item></channel></rss>";
        assertThat(parse(xml)).singleElement().satisfies(i -> assertThat(i.title()).isEqualTo("RBI keeps rate"));
    }

    @Test
    void controlCharactersAndLengthAreCleaned() {
        String title = "AB\u202Ec\u200B " + "x".repeat(400);       // bidi override and zero-width space are removed
        String xml = "<rss><channel><item><title>" + title + "</title><link>https://a/1</link></item></channel></rss>";
        FeedItem item = parse(xml).getFirst();
        assertThat(item.title()).startsWith("ABc ").hasSizeLessThanOrEqualTo(300).endsWith("…");
    }

    @Test
    void notXmlIsRefused() {
        assertThatThrownBy(() -> parse("<html><body>oops")).isInstanceOf(IllegalArgumentException.class);
    }
}
