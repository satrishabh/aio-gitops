package com.aio.platform.web;

import com.aio.platform.catalog.CatalogGraph;
import com.aio.platform.catalog.CatalogDrift;
import com.aio.platform.catalog.CatalogModel;
import com.aio.platform.repo.ProjectRepo;
import com.aio.platform.catalog.CatalogService;
import com.aio.platform.security.UserScope;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import org.springframework.web.bind.annotation.*;

/**
 * System catalog (docs/SYSTEM-CATALOG.md): every system, component, resource, external service, environment, cluster,
 * hostname, tenant and owner, and how they relate. Admins see everything; other users see their own projects' entities
 * in full and what those connect to as summaries.
 */
@RestController
@RequestMapping("/api/catalog")
public class CatalogController {
    private final CatalogService catalog;
    private final ProjectRepo projects;

    public CatalogController(CatalogService catalog, ProjectRepo projects) {
        this.catalog = catalog;
        this.projects = projects;
    }

    @GetMapping
    public Map<String, Object> all() {
        CatalogGraph g = visible();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("entities", g.entities().entrySet().stream().map(e -> json(e.getKey(), e.getValue())).toList());
        out.put("relations", g.relations());
        out.put("problems", g.problems());
        out.put("builtAt", g.builtAt());
        out.put("admin", UserScope.admin());
        return out;
    }

    /** The vocabulary: kinds and relation types (with inverse names and how failures propagate). */
    @GetMapping("/schema")
    public Map<String, Object> schema() {
        return Map.of(
                "kinds", Arrays.stream(CatalogModel.Kind.values()).map(k -> Map.of("id", k.id(), "description", k.description)).toList(),
                "relations", Arrays.stream(CatalogModel.RelationType.values())
                        .map(t -> Map.of("id", t.id, "inverse", t.inverse, "propagation", t.propagation.name())).toList());
    }

    @GetMapping("/entity")
    public Map<String, Object> entity(@RequestParam String ref) {
        CatalogGraph g = visible();
        var e = g.entities().get(ref);
        if (e == null) throw new NoSuchElementException();
        Map<String, Object> out = json(ref, e);
        out.put("outgoing", g.outgoing(ref));
        out.put("incoming", g.incoming(ref));
        out.put("problems", g.problems().stream().filter(p -> p.where().equals(ref) || p.where().endsWith("(" + ref + ")")).toList());
        return out;
    }

    /** What stops working or degrades if {@code ref} fails (within what the user may see). */
    @GetMapping("/impact")
    public Map<String, Object> impact(@RequestParam String ref) {
        CatalogGraph full = catalog.graph();
        CatalogGraph g = visible();
        if (!g.entities().containsKey(ref)) throw new NoSuchElementException();
        List<CatalogGraph.Affected> affected = full.impact(ref).stream().filter(a -> g.entities().containsKey(a.ref())).toList();
        return Map.of("ref", ref, "affected", affected);
    }

    /**
     * The catalog as seen from one project's page: owner, system, what it depends on, and what would be affected if it
     * failed. Same access rule as the project itself.
     */
    @GetMapping("/project/{id}")
    public Map<String, Object> project(@PathVariable Long id) {
        var p = UserScope.project(projects, id);
        String ref = "component:" + CatalogService.slug(p.name);
        CatalogGraph full = catalog.graph();
        CatalogGraph g = visible();
        var e = g.entities().get(ref);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ref", ref);
        out.put("builtAt", g.builtAt());
        if (e == null) {   // not in the graph yet (a rebuild follows the next project change)
            out.put("found", false);
            return out;
        }
        out.put("found", true);
        out.put("declared", e.sources.stream().anyMatch(s -> s.startsWith("catalog/")));
        out.put("owner", e.owner);
        out.put("system", e.system);
        out.put("tenant", e.tenant);
        out.put("lifecycle", e.lifecycle);
        out.put("title", e.title);
        List<String> needs = List.of("dependsOn", "runsOn", "deployedTo");
        out.put("dependsOn", g.outgoing(ref).stream().filter(r -> needs.contains(r.type()))
                .map(r -> summary(g, r.target(), r.type())).toList());
        out.put("affected", full.impact(ref).stream().filter(a -> g.entities().containsKey(a.ref()))
                .map(a -> {
                    Map<String, Object> m = summary(g, a.ref(), null);
                    m.put("path", a.path());
                    return m;
                }).toList());
        out.put("problems", g.problems().stream().filter(x -> x.where().equals(ref)).toList());
        CatalogDrift.check(g).stream().filter(d -> d.ref().equals(ref) && d.suggestion() != null).findFirst()
                .ifPresent(d -> out.put("suggestion", d.suggestion()));
        return out;
    }

    /** Admin: where catalog/ and what AIO runs disagree (docs/SYSTEM-CATALOG.md, "Drift"). */
    @GetMapping("/drift")
    public Map<String, Object> drift() {
        if (!UserScope.admin()) throw new SecurityException("only admins can see catalog drift");
        CatalogGraph g = catalog.graph();
        return Map.of("items", CatalogDrift.check(g), "builtAt", g.builtAt());
    }

    private static Map<String, Object> summary(CatalogGraph g, String ref, String relation) {
        var e = g.entities().get(ref);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ref", ref);
        m.put("kind", e == null ? null : e.kind);
        m.put("title", e == null ? null : e.title);
        if (relation != null) m.put("relation", relation);
        return m;
    }

    @PostMapping("/refresh")
    public Map<String, Object> refresh() {
        if (!UserScope.admin()) throw new SecurityException("only admins can reload the catalog");
        CatalogGraph g = catalog.refresh();
        return Map.of("entities", g.entities().size(), "relations", g.relations().size(), "problems", g.problems().size(),
                "builtAt", g.builtAt());
    }

    private CatalogGraph visible() {
        return catalog.visible();
    }

    public static Map<String, Object> json(String ref, CatalogModel.Entity e) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ref", ref);
        m.put("kind", e.kind);
        m.put("name", e.name);
        m.put("title", e.title);
        m.put("type", e.type);
        m.put("description", e.description);
        m.put("owner", e.owner);
        m.put("system", e.system);
        m.put("tenant", e.tenant);
        m.put("lifecycle", e.lifecycle);
        m.put("attributes", e.attributes);
        m.put("links", e.links);
        m.put("sources", e.sources);
        return m;
    }
}
