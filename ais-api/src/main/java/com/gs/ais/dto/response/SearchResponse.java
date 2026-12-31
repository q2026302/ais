package com.gs.ais.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;

@Schema(description = "全局搜索结果")
public class SearchResponse {

    private long total;
    private List<SearchItem> items;

    public SearchResponse() {
    }

    public SearchResponse(long total, List<SearchItem> items) {
        this.total = total;
        this.items = items;
    }

    public long getTotal() { return total; }
    public void setTotal(long total) { this.total = total; }
    public List<SearchItem> getItems() { return items; }
    public void setItems(List<SearchItem> items) { this.items = items; }
}
