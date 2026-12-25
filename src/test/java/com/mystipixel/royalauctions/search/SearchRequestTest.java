package com.mystipixel.royalauctions.search;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class SearchRequestTest {

    private static SearchRequest parse(String search) {
        return SearchRequest.parse(search, new SearchTerms());
    }

    @Test void filtersAreTakenOutOfTheText() {
        SearchRequest r = parse("diamond SELLER:Alex min:1.5k  sword max: 5m");
        assertEquals("diamond sword", r.text());
        assertEquals("Alex", r.seller());
        assertEquals(1500, r.minPrice());
        assertEquals(5_000_000, r.maxPrice());
    }

    @Test void filtersAloneLeaveNoText() {
        SearchRequest r = parse("max:0");
        assertNull(r.text());
        assertEquals(0, r.maxPrice());
        assertEquals(SearchTerms.Match.NONE, r.match());
    }

    @Test void whatIsNoFilterStaysInTheText() {
        assertEquals("max:cheap", parse("max:cheap").text());
        assertEquals("minecraft:sharpness", parse("minecraft:sharpness").text());
        assertEquals("reseller:Alex", parse("reseller:Alex").text());
        assertEquals("seller:", parse("seller:").text());
        assertNull(parse("  ").text());
        assertNull(parse(null).text());
    }

    @Test void theLastOfTwoCounts() {
        assertEquals(20, parse("min:10 min:20").minPrice());
    }
}
