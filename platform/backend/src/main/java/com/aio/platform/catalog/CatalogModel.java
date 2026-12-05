package com.aio.platform.catalog;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;

/**
 * The system catalog's vocabulary (docs/SYSTEM-CATALOG.md): what kinds of things exist and how they relate.
 * Every entity is addressed by a ref {@code kind:name}, e.g. {@code component:sarvaikam} or {@code resource:postgres-core}.
 */
public final class CatalogModel {
    private CatalogModel() {}

    public static final String NAME_PATTERN = "[a-z0-9]([a-z0-9.-]{0,61}[a-z0-9])?";

    public enum Kind {
        GROUP("People or teams that own things"),
        TENANT("An isolation boundary: workloads of one tenant only reach each other"),
        SYSTEM("A product made of components and resources"),
        COMPONENT("A deployable piece of software: an app, service, website or worker"),
        RESOURCE("Infrastructure a component needs: VM, database, bucket, DNS zone, certificate, registry"),
        EXTERNAL("A third-party service the platform relies on"),
        ENVIRONMENT("A delivery stage (dev, staging, prod) mapped to a cluster namespace"),
        CLUSTER("A Kubernetes cluster that runs environments"),
        HOSTNAME("A public hostname (and path) routed to a component");

        public final String description;

        Kind(String description) { this.description = description; }

        public String id() { return name().toLowerCase(Locale.ROOT); }

        public static Optional<Kind> of(String id) {
            return Arrays.stream(values()).filter(k -> k.id().equals(id)).findFirst();
        }
    }

    /** How a failure travels along a relation: used by impact analysis. */
    public enum Propagation {
        /** The source stops working when the target does (component dependsOn database). */
        TO_SOURCE,
        /** The target is degraded when the source fails (component partOf system). */
        TO_TARGET,
        /** Informational only (ownership, backups, management). */
        NONE
    }

    public enum RelationType {
        OWNED_BY("ownedBy", "owns", Propagation.NONE),
        PART_OF("partOf", "hasPart", Propagation.TO_TARGET),
        DEPENDS_ON("dependsOn", "dependencyOf", Propagation.TO_SOURCE),
        RUNS_ON("runsOn", "hosts", Propagation.TO_SOURCE),
        DEPLOYED_TO("deployedTo", "hostsDeploymentOf", Propagation.TO_SOURCE),
        ROUTES_TO("routesTo", "servedAt", Propagation.TO_SOURCE),
        BELONGS_TO("belongsTo", "hasMember", Propagation.NONE),
        BACKS_UP_TO("backsUpTo", "holdsBackupsOf", Propagation.NONE),
        MANAGED_BY("managedBy", "manages", Propagation.NONE);

        public final String id, inverse;
        public final Propagation propagation;

        RelationType(String id, String inverse, Propagation propagation) {
            this.id = id;
            this.inverse = inverse;
            this.propagation = propagation;
        }

        public static Optional<RelationType> of(String id) {
            return Arrays.stream(values()).filter(t -> t.id.equals(id)).findFirst();
        }
    }

    /** One thing in the catalog. Mutable while the graph is assembled (derived data, then declared overlays). */
    public static final class Entity {
        public String kind, name, title, type, description, owner, system, tenant, lifecycle;
        public Map<String, Object> attributes = new LinkedHashMap<>();
        public List<Map<String, String>> links = new ArrayList<>();
        /** Explicit relations: type id → target refs. owner, system and tenant become relations too. */
        public Map<String, List<String>> relations = new LinkedHashMap<>();
        /** Where the entity came from: "aio" (derived from AIO's records) and/or "catalog/&lt;file&gt;". */
        public TreeSet<String> sources = new TreeSet<>();

        public Entity() {}

        public Entity(Kind kind, String name) {
            this.kind = kind.id();
            this.name = name;
        }

        public String ref() { return kind + ":" + name; }

        public Entity relate(RelationType type, String target) {
            List<String> targets = relations.computeIfAbsent(type.id, k -> new ArrayList<>());
            if (!targets.contains(target)) targets.add(target);
            return this;
        }

        public Entity attr(String key, Object value) {
            if (value != null && !"".equals(value)) attributes.put(key, value);
            return this;
        }

        /** Overlays {@code o} (declared data) on this entity (derived data): declared values win, lists are merged. */
        void overlay(Entity o) {
            if (o.title != null) title = o.title;
            if (o.type != null) type = o.type;
            if (o.description != null) description = o.description;
            if (o.owner != null) owner = o.owner;
            if (o.system != null) system = o.system;
            if (o.tenant != null) tenant = o.tenant;
            if (o.lifecycle != null) lifecycle = o.lifecycle;
            attributes.putAll(o.attributes);
            for (var l : o.links) if (!links.contains(l)) links.add(l);
            o.relations.forEach((t, targets) -> targets.forEach(x -> {
                List<String> mine = relations.computeIfAbsent(t, k -> new ArrayList<>());
                if (!mine.contains(x)) mine.add(x);
            }));
            sources.addAll(o.sources);
        }

        /** A copy with only identity fields: shown to users who may see that the entity exists but not its details. */
        Entity summary() {
            Entity e = new Entity();
            e.kind = kind;
            e.name = name;
            e.title = title;
            e.type = type;
            e.sources = new TreeSet<>(sources);
            return e;
        }
    }

    public record Relation(String source, String type, String target) {}

    public record Problem(String severity, String where, String message) {
        public static Problem error(String where, String message) { return new Problem("error", where, message); }
        public static Problem warning(String where, String message) { return new Problem("warning", where, message); }
    }

    /** Splits {@code kind:name}; empty if malformed or the kind is unknown. */
    public static Optional<String[]> parseRef(String ref) {
        if (ref == null) return Optional.empty();
        int i = ref.indexOf(':');
        if (i <= 0) return Optional.empty();
        String kind = ref.substring(0, i), name = ref.substring(i + 1);
        if (Kind.of(kind).isEmpty() || !name.matches(NAME_PATTERN)) return Optional.empty();
        return Optional.of(new String[]{kind, name});
    }
}
