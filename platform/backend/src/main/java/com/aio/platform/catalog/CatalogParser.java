package com.aio.platform.catalog;

import com.aio.platform.catalog.CatalogModel.Entity;
import com.aio.platform.catalog.CatalogModel.Kind;
import com.aio.platform.catalog.CatalogModel.Problem;
import com.aio.platform.catalog.CatalogModel.RelationType;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/**
 * Reads declared catalog files ({@code catalog/*.yaml} in the GitOps repo): one entity per YAML document.
 * <pre>
 * kind: resource
 * name: postgres-core
 * title: Core PostgreSQL
 * type: database
 * owner: platform            # group (bare name or group:x)
 * system: aio                # system
 * tenant: sarvaikam          # optional
 * lifecycle: production      # experimental | production | deprecated
 * description: ...
 * attributes: {engine: postgres 18, namespace: aio-validation}
 * links: [{title: Runbook, url: https://...}]
 * relations:
 *   runsOn: [cluster:oracle]
 *   backsUpTo: [resource:offsite-backups]
 * </pre>
 * The catalog is not a secret store: attribute names or values that look like credentials are rejected.
 */
public final class CatalogParser {
    private CatalogParser() {}

    static final Set<String> FIELDS = Set.of("kind", "name", "title", "type", "description", "owner", "system", "tenant",
            "lifecycle", "attributes", "links", "relations");
    static final Set<String> LIFECYCLES = Set.of("experimental", "production", "deprecated");
    static final Pattern SECRET_KEY = Pattern.compile("(?i).*(password|passwd|secret|token|credential|api[-_]?key|private[-_]?key|par[-_]?url).*");
    static final Pattern SECRET_VALUE = Pattern.compile("(?s).*(-----BEGIN [A-Z ]*PRIVATE KEY|[a-z][a-z0-9+.-]*://[^/@\\s:]+:[^/@\\s]+@|/p/[A-Za-z0-9_-]{20,}/n/).*");
    static final int MAX_DOCUMENTS = 500;

    public record Result(List<Entity> entities, List<Problem> problems) {}

    public static Result parse(String file, String text) {
        List<Entity> entities = new ArrayList<>();
        List<Problem> problems = new ArrayList<>();
        LoaderOptions options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        options.setMaxAliasesForCollections(10);
        int index = 0;
        try {
            for (Object doc : new Yaml(new SafeConstructor(options)).loadAll(text == null ? "" : text)) {
                index++;
                if (doc == null) continue;
                if (index > MAX_DOCUMENTS) {
                    problems.add(Problem.error(file, "more than " + MAX_DOCUMENTS + " documents"));
                    break;
                }
                String where = file + "#" + index;
                if (!(doc instanceof Map<?, ?> map)) {
                    problems.add(Problem.error(where, "each document must be a mapping"));
                    continue;
                }
                Entity e = entity(where, map, problems);
                if (e != null) {
                    e.sources.add(file);
                    entities.add(e);
                }
            }
        } catch (RuntimeException ex) {
            problems.add(Problem.error(file, "not valid YAML: " + firstLine(ex.getMessage())));
        }
        return new Result(entities, problems);
    }

    private static Entity entity(String doc, Map<?, ?> map, List<Problem> problems) {
        int before = problems.size();
        for (Object key : map.keySet()) {
            if (!FIELDS.contains(String.valueOf(key))) problems.add(Problem.error(doc, "unknown field '" + key + "'"));
        }
        String kind = text(map, "kind"), name = text(map, "name");
        if (kind == null || CatalogModel.Kind.of(kind).isEmpty()) {
            problems.add(Problem.error(doc, "kind must be one of " + kinds()));
            return null;
        }
        if (name == null || !name.matches(CatalogModel.NAME_PATTERN)) {
            problems.add(Problem.error(doc, "name must be lowercase letters, digits, '.' or '-' (max 63)"));
            return null;
        }
        final String where = doc + " (" + kind + ":" + name + ")";
        Entity e = new Entity(Kind.of(kind).orElseThrow(), name);
        e.title = text(map, "title");
        e.type = text(map, "type");
        e.description = text(map, "description");
        e.lifecycle = text(map, "lifecycle");
        if (e.lifecycle != null && !LIFECYCLES.contains(e.lifecycle))
            problems.add(Problem.error(where, "lifecycle must be one of " + LIFECYCLES));
        e.owner = ref(where, "owner", text(map, "owner"), Kind.GROUP, problems);
        e.system = ref(where, "system", text(map, "system"), Kind.SYSTEM, problems);
        e.tenant = ref(where, "tenant", text(map, "tenant"), Kind.TENANT, problems);

        Object attrs = map.get("attributes");
        if (attrs instanceof Map<?, ?> a) {
            a.forEach((k, v) -> {
                String key = String.valueOf(k);
                if (SECRET_KEY.matcher(key).matches()) {
                    problems.add(Problem.error(where, "attribute '" + key + "' looks like a credential; the catalog is not a secret store"));
                } else if (!(v instanceof String || v instanceof Number || v instanceof Boolean || v instanceof List<?>)) {
                    problems.add(Problem.error(where, "attribute '" + key + "' must be a string, number, boolean or list"));
                } else {
                    e.attributes.put(key, v);
                }
            });
        } else if (attrs != null) {
            problems.add(Problem.error(where, "attributes must be a mapping"));
        }

        Object links = map.get("links");
        if (links instanceof List<?> l) {
            for (Object item : l) {
                if (item instanceof Map<?, ?> m && m.get("url") instanceof String url && url.startsWith("https://")) {
                    Map<String, String> link = new LinkedHashMap<>();
                    link.put("title", m.get("title") == null ? url : String.valueOf(m.get("title")));
                    link.put("url", url);
                    e.links.add(link);
                } else {
                    problems.add(Problem.error(where, "each link needs an https:// url"));
                }
            }
        } else if (links != null) {
            problems.add(Problem.error(where, "links must be a list"));
        }

        Object rels = map.get("relations");
        if (rels instanceof Map<?, ?> r) {
            r.forEach((t, targets) -> {
                var type = RelationType.of(String.valueOf(t));
                if (type.isEmpty()) {
                    problems.add(Problem.error(where, "unknown relation '" + t + "'"));
                    return;
                }
                if (!(targets instanceof List<?> list)) {
                    problems.add(Problem.error(where, "relation '" + t + "' must be a list of kind:name refs"));
                    return;
                }
                for (Object target : list) {
                    String ref = String.valueOf(target);
                    if (CatalogModel.parseRef(ref).isEmpty()) problems.add(Problem.error(where, "'" + ref + "' is not a kind:name ref"));
                    else e.relate(type.get(), ref);
                }
            });
        } else if (rels != null) {
            problems.add(Problem.error(where, "relations must be a mapping"));
        }

        if (containsSecret(map)) problems.add(Problem.error(where, "a value looks like a credential (private key, URL with a password, or a pre-authenticated URL)"));
        return problems.size() == before ? e : null;
    }

    /** Accepts {@code name} (the field's default kind) or an explicit {@code kind:name}. */
    private static String ref(String where, String field, String value, Kind kind, List<Problem> problems) {
        if (value == null) return null;
        String ref = value.contains(":") ? value : kind.id() + ":" + value;
        var parsed = CatalogModel.parseRef(ref);
        if (parsed.isEmpty() || !parsed.get()[0].equals(kind.id())) {
            problems.add(Problem.error(where, field + " must name a " + kind.id()));
            return null;
        }
        return ref;
    }

    static boolean containsSecret(Object value) {
        if (value instanceof String s) return SECRET_VALUE.matcher(s).matches();
        if (value instanceof Map<?, ?> m) return m.values().stream().anyMatch(CatalogParser::containsSecret);
        if (value instanceof List<?> l) return l.stream().anyMatch(CatalogParser::containsSecret);
        return false;
    }

    private static String text(Map<?, ?> map, String key) {
        Object v = map.get(key);
        if (v == null) return null;
        String s = String.valueOf(v).strip();
        return s.isEmpty() ? null : s;
    }

    private static List<String> kinds() {
        return java.util.Arrays.stream(Kind.values()).map(Kind::id).toList();
    }

    private static String firstLine(String s) {
        if (s == null) return "parse error";
        int i = s.indexOf('\n');
        return i < 0 ? s : s.substring(0, i);
    }
}
