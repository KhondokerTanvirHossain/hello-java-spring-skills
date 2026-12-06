package com.elioo.audit.adapter.in.controller;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.web.util.UriComponentsBuilder;

/** Links to another page of the same search: the query's parameters, URL-encoded as values, never as markup. */
final class PageLinks {

    private PageLinks() {
    }

    /** {@code path?k=v&…} for the query, with {@code page} set (or left out when null). */
    static String of(String path, Map<String, String> query, Integer page) {
        Map<String, String> params = new LinkedHashMap<>(query);
        params.remove("page");
        if (page != null) {
            params.put("page", page.toString());
        }
        UriComponentsBuilder builder = UriComponentsBuilder.fromPath(path);
        Map<String, String> variables = new LinkedHashMap<>();
        int index = 0;
        for (Map.Entry<String, String> param : params.entrySet()) {
            String variable = "v" + index++;
            builder.queryParam(param.getKey(), "{" + variable + "}");
            variables.put(variable, param.getValue());
        }
        return builder.encode().buildAndExpand(variables).toUriString();
    }
}
