package com.ledger.service.ai;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.text.Normalizer;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

@Component
public class LedgerKnowledge {
    public record Source(String id, String title, String text) {}
    private record Entry(String id, String title, List<String> keywords, String text) {}
    private record Hit(Entry entry, int rank) {}

    private final List<Entry> entries;

    public LedgerKnowledge(ObjectMapper json) {
        try (var data = new ClassPathResource("ledger/knowledge.json").getInputStream()) {
            entries = List.copyOf(json.readValue(data, new TypeReference<List<Entry>>() {}));
        } catch (IOException error) {
            throw new IllegalStateException("无法加载本地记账规则", error);
        }
    }

    public List<Source> search(String text) {
        String query = Normalizer.normalize(text, Normalizer.Form.NFKC).replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
        return entries.stream().map(entry -> new Hit(entry, entry.keywords().stream()
                        .filter(query::contains).mapToInt(String::length).sum()))
                .filter(hit -> hit.rank() > 0)
                .sorted(Comparator.comparingInt(Hit::rank).reversed())
                .limit(3)
                .map(hit -> new Source(hit.entry().id(), hit.entry().title(), hit.entry().text()))
                .toList();
    }
}
