package com.aio.platform.catalog;

import com.aio.platform.catalog.CatalogModel.Entity;
import com.aio.platform.catalog.CatalogModel.Relation;
import com.aio.platform.catalog.CatalogModel.RelationType;
import java.util.ArrayList;
import java.util.List;

/**
 * Differences between what {@code catalog/} declares and what AIO actually runs (docs/SYSTEM-CATALOG.md, "Drift").
 * Pure function over a built graph, so it is cheap to run on every request.
 */
public final class CatalogDrift {
    private CatalogDrift() {}

    /** Drift kinds, in the order they are reported. */
    public static final String UNDECLARED = "undeclared", ORPHANED = "orphaned", DEPRECATED_DEPLOYED = "deprecated-deployed",
            MULTI_ROUTE = "multi-route", ERROR = "error";

    /**
     * One difference. {@code suggestion} is a ready-to-paste {@code catalog/} entry when the fix is to declare something.
     */
    public record Item(String kind, String ref, String message, String suggestion) {}

    public static List<Item> check(CatalogGraph g) {
        List<Item> out = new ArrayList<>();
        for (Entity e : g.entities().values()) {
            if (!"component".equals(e.kind) && !"hostname".equals(e.kind)) continue;
            String ref = e.ref();
            if ("component".equals(e.kind)) {
                if (derivedOnly(e)) {
                    out.add(new Item(UNDECLARED, ref, "Onboarded in AIO but not described in catalog/: no owner or system",
                            suggestion(g, e)));
                } else if (!e.sources.contains("aio") && targets(g, ref, RelationType.RUNS_ON, RelationType.DEPLOYED_TO).isEmpty()) {
                    out.add(new Item(ORPHANED, ref, "Declared in " + String.join(", ", e.sources)
                            + ", but AIO has no project with this name and the entry does not say where it runs (add runsOn, "
                            + "or remove the entry if the app was deleted or renamed)", null));
                }
                List<String> deployed = targets(g, ref, RelationType.DEPLOYED_TO);
                if ("deprecated".equals(e.lifecycle) && !deployed.isEmpty()) {
                    out.add(new Item(DEPRECATED_DEPLOYED, ref, "Marked deprecated but still deployed to "
                            + String.join(", ", deployed), null));
                }
            } else {
                List<String> routes = targets(g, ref, RelationType.ROUTES_TO);
                if (routes.size() > 1) {
                    out.add(new Item(MULTI_ROUTE, ref, "Routes to more than one component: " + String.join(", ", routes)
                            + " (the declared routesTo and AIO's domain record disagree)", null));
                }
            }
        }
        g.problems().stream().filter(p -> "error".equals(p.severity()))
                .forEach(p -> out.add(new Item(ERROR, p.where(), p.message(), null)));
        return out;
    }

    /** Only AIO knows about it: nobody has declared an owner, system or lifecycle for it in catalog/. */
    static boolean derivedOnly(Entity e) {
        return e.sources.size() == 1 && e.sources.contains("aio");
    }

    private static List<String> targets(CatalogGraph g, String ref, RelationType... types) {
        List<String> ids = java.util.Arrays.stream(types).map(t -> t.id).toList();
        return g.outgoing(ref).stream().filter(r -> ids.contains(r.type())).map(Relation::target).toList();
    }

    /**
     * A starting entry for catalog/applications.yaml. The owner is the group named after the component's tenant when
     * one exists; otherwise a placeholder, because owners are groups and AIO does not know which team owns an app.
     */
    static String suggestion(CatalogGraph g, Entity e) {
        String tenant = e.tenant == null ? null : e.tenant.substring(e.tenant.indexOf(':') + 1);
        String owner = tenant != null && g.entities().containsKey("group:" + tenant) ? tenant : "<group>";
        String system = tenant != null && g.entities().containsKey("system:" + tenant) ? tenant : "<system>";
        return "kind: component\nname: " + e.name + "\nowner: " + owner + "\nsystem: " + system
                + "\nlifecycle: experimental   # experimental | production | deprecated\n";
    }
}
