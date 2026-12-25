package com.mystipixel.royalauctions.search;

import com.mystipixel.royalauctions.currency.Amounts;
import com.mystipixel.royalauctions.data.ListingQuery;
import com.mystipixel.royalauctions.data.ListingType;
import com.mystipixel.royalauctions.data.SortOrder;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A search as typed, split into the text to look for and its filters: {@code seller:Name}, {@code min:1m} and
 * {@code max:5m}, anywhere in the text. A filter that can't be read (a price that is no number) stays part of the
 * text, so it finds nothing rather than too much. Written twice, the last one counts.
 */
public record SearchRequest(String text, String seller, Double minPrice, Double maxPrice, SearchTerms.Match match) {

    private static final Pattern FILTER = Pattern.compile("(?<!\\S)(seller|min|max):\\s*(\\S+)", Pattern.CASE_INSENSITIVE);

    public static SearchRequest parse(String search, SearchTerms terms) {
        if (search == null || search.isBlank()) {
            return new SearchRequest(null, null, null, null, SearchTerms.Match.NONE);
        }
        String seller = null;
        Double min = null, max = null;
        StringBuilder rest = new StringBuilder();
        Matcher filter = FILTER.matcher(search);
        while (filter.find()) {
            String value = filter.group(2);
            String kind = filter.group(1).toLowerCase(Locale.ROOT);
            if (kind.equals("seller")) {
                seller = value;
            } else {
                Double price = value.equals("0") ? Double.valueOf(0) : Amounts.parse(value);
                if (price == null) {
                    continue; // left in the text
                }
                if (kind.equals("min")) min = price;
                else max = price;
            }
            filter.appendReplacement(rest, "");
        }
        filter.appendTail(rest);
        String text = rest.toString().trim().replaceAll("\\s+", " ");
        return new SearchRequest(text.isEmpty() ? null : text, seller, min, max,
                text.isEmpty() ? SearchTerms.Match.NONE : terms.resolve(text));
    }

    public ListingQuery query(String category, String tier, ListingType type, SortOrder sort) {
        return new ListingQuery(category, tier, type, text, sort, match.itemNames(), match.enchantmentTokens(),
                seller, minPrice, maxPrice);
    }
}
