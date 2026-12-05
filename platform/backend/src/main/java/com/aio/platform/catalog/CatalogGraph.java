package com.aio.platform.catalog;

import com.aio.platform.catalog.CatalogModel.Entity;
import com.aio.platform.catalog.CatalogModel.Problem;
import com.aio.platform.catalog.CatalogModel.Propagation;
import com.aio.platform.catalog.CatalogModel.Relation;
import com.aio.platform.catalog.CatalogModel.RelationType;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * The assembled catalog: entities merged from AIO's own records (derived) and the declared files, plus every relation
 * between them. Immutable once built.
 */
public final class CatalogGraph {
    private final Map<String, Entity> entities;
    private final List<Relation> relations;
    private final List<Problem> problems;
    private final Instant builtAt;

    private CatalogGraph(Map<String, Entity> entities, List<Relation> relations, List<Problem> problems, Instant builtAt) {
        this.entities = entities;
        this.relations = relations;
        this.problems = problems;
        this.builtAt = builtAt;
    }

    public Map<String, Entity> entities() { return entities; }
    public List<Relation> relations() { return relations; }
    public List<Problem> problems() { return problems; }
    public Instant builtAt() { return builtAt; }

    /**
     * Derived entities first, declared ones overlaid (declared wins for scalar fields; lists and relations merge).
     * A ref declared twice in the files is an error; relations to unknown refs are dropped and reported (errors for
     * declared relations, warnings for derived ones, which only appear when the files have not described a target).
     */
    public static CatalogGraph build(Collection<Entity> derived, Collection<Entity> declared, List<Problem> earlier) {
        List<Problem> problems = new ArrayList<>(earlier);
        Map<String, Entity> byRef = new TreeMap<>();
        for (Entity e : derived) {
            Entity existing = byRef.get(e.ref());
            if (existing == null) byRef.put(e.ref(), e);
            else existing.overlay(e);
        }
        Map<String, String> declaredIn = new LinkedHashMap<>();
        for (Entity e : declared) {
            String file = e.sources.isEmpty() ? "?" : e.sources.first();
            String first = declaredIn.putIfAbsent(e.ref(), file);
            if (first != null) {
                problems.add(Problem.error(file, e.ref() + " is already declared in " + first));
                continue;
            }
            Entity existing = byRef.get(e.ref());
            if (existing == null) byRef.put(e.ref(), e);
            else existing.overlay(e);
        }

        Set<Relation> relations = new LinkedHashSet<>();
        for (Entity e : byRef.values()) {
            boolean declaredEntity = declaredIn.containsKey(e.ref());
            add(relations, problems, byRef, e, RelationType.OWNED_BY.id, e.owner, declaredEntity);
            add(relations, problems, byRef, e, RelationType.PART_OF.id, e.system, declaredEntity);
            add(relations, problems, byRef, e, RelationType.BELONGS_TO.id, e.tenant, declaredEntity);
            e.relations.forEach((type, targets) -> targets.forEach(t -> add(relations, problems, byRef, e, type, t, declaredEntity)));
        }
        for (Entity e : byRef.values()) {
            if (!e.kind.equals("group") && !e.kind.equals("tenant") && !e.kind.equals("environment") && !e.kind.equals("hostname")
                    && e.owner == null && declaredIn.containsKey(e.ref())) {
                problems.add(Problem.warning(e.ref(), "no owner"));
            }
        }
        List<Relation> sorted = relations.stream()
                .sorted(Comparator.comparing(Relation::source).thenComparing(Relation::type).thenComparing(Relation::target)).toList();
        return new CatalogGraph(byRef, sorted, List.copyOf(problems), Instant.now());
    }

    private static void add(Set<Relation> out, List<Problem> problems, Map<String, Entity> byRef, Entity source, String type,
                            String target, boolean declared) {
        if (target == null) return;
        if (target.equals(source.ref())) {
            problems.add(Problem.error(source.ref(), "relates to itself (" + type + ")"));
            return;
        }
        if (!byRef.containsKey(target)) {
            String msg = type + " " + target + ": no such entity";
            problems.add(declared ? Problem.error(source.ref(), msg) : Problem.warning(source.ref(), msg + " (declare it in catalog/)"));
            return;
        }
        out.add(new Relation(source.ref(), type, target));
    }

    public List<Relation> outgoing(String ref) {
        return relations.stream().filter(r -> r.source().equals(ref)).toList();
    }

    public List<Relation> incoming(String ref) {
        return relations.stream().filter(r -> r.target().equals(ref)).toList();
    }

    /** One entity that would be affected if {@code ref} failed, with the chain of refs from the failure to it. */
    public record Affected(String ref, List<String> path) {}

    /**
     * Everything that stops working or degrades when {@code ref} fails, following each relation's propagation:
     * a dependsOn/runsOn/deployedTo/routesTo source is affected by its target; a partOf target by its source.
     * Breadth first, so each entity is reported with a shortest path.
     */
    public List<Affected> impact(String ref) {
        if (!entities.containsKey(ref)) return List.of();
        Map<String, List<String>> affectedBy = new LinkedHashMap<>();   // failed ref → refs it affects directly
        for (Relation r : relations) {
            var type = RelationType.of(r.type()).orElseThrow();
            if (type.propagation == Propagation.TO_SOURCE) affectedBy.computeIfAbsent(r.target(), k -> new ArrayList<>()).add(r.source());
            else if (type.propagation == Propagation.TO_TARGET) affectedBy.computeIfAbsent(r.source(), k -> new ArrayList<>()).add(r.target());
        }
        Map<String, List<String>> paths = new LinkedHashMap<>();
        paths.put(ref, List.of(ref));
        ArrayDeque<String> queue = new ArrayDeque<>(List.of(ref));
        while (!queue.isEmpty()) {
            String current = queue.poll();
            for (String next : affectedBy.getOrDefault(current, List.of())) {
                if (paths.containsKey(next)) continue;
                List<String> path = new ArrayList<>(paths.get(current));
                path.add(next);
                paths.put(next, List.copyOf(path));
                queue.add(next);
            }
        }
        paths.remove(ref);
        return paths.entrySet().stream().map(e -> new Affected(e.getKey(), e.getValue())).toList();
    }

    /**
     * The part of the catalog one user may see: {@code full} entities with all details, and their direct neighbours
     * as summaries (kind, name, title, type), so a project owner sees what their app runs on without infra details.
     */
    public CatalogGraph view(Set<String> full) {
        Set<String> visible = new LinkedHashSet<>(full);
        for (Relation r : relations) {
            if (full.contains(r.source())) visible.add(r.target());
            if (full.contains(r.target())) visible.add(r.source());
        }
        Map<String, Entity> out = new TreeMap<>();
        for (String ref : visible) {
            Entity e = entities.get(ref);
            if (e != null) out.put(ref, full.contains(ref) ? e : e.summary());
        }
        List<Relation> rels = relations.stream()
                .filter(r -> (full.contains(r.source()) || full.contains(r.target())) && out.containsKey(r.source()) && out.containsKey(r.target()))
                .toList();
        List<Problem> probs = problems.stream().filter(p -> full.stream().anyMatch(f -> p.where().startsWith(f))).toList();
        return new CatalogGraph(out, rels, probs, builtAt);
    }
}
