package com.aio.platform.catalog;

import static org.junit.jupiter.api.Assertions.*;

import com.aio.platform.catalog.CatalogModel.Entity;
import com.aio.platform.catalog.CatalogModel.Kind;
import com.aio.platform.catalog.CatalogModel.Problem;
import com.aio.platform.catalog.CatalogModel.RelationType;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

class CatalogTest {

    @Test
    void parsesEntitiesWithDefaultRefKinds() {
        var r = CatalogParser.parse("catalog/x.yaml", """
                kind: resource
                name: postgres-core
                type: database
                owner: platform
                system: aio
                tenant: sarvaikam
                lifecycle: production
                attributes: {engine: PostgreSQL 18, replicas: 1}
                links: [{title: Runbook, url: https://example.com/runbook}]
                relations:
                  runsOn: [cluster:oracle]
                ---
                kind: group
                name: platform
                """);
        assertEquals(List.of(), r.problems());
        Entity e = r.entities().get(0);
        assertEquals("resource:postgres-core", e.ref());
        assertEquals("group:platform", e.owner);
        assertEquals("system:aio", e.system);
        assertEquals("tenant:sarvaikam", e.tenant);
        assertEquals(List.of("cluster:oracle"), e.relations.get("runsOn"));
        assertEquals(Set.of("catalog/x.yaml"), e.sources);
        assertEquals(2, r.entities().size());
    }

    @Test
    void rejectsMalformedEntities() {
        for (String doc : List.of(
                "kind: robot\nname: x",
                "kind: component\nname: Bad_Name",
                "kind: component\nname: a\ncolour: red",
                "kind: component\nname: a\nlifecycle: forever",
                "kind: component\nname: a\nowner: system:aio",
                "kind: component\nname: a\nrelations: {knows: [component:b]}",
                "kind: component\nname: a\nrelations: {dependsOn: [b]}",
                "kind: component\nname: a\nlinks: [{url: http://insecure.example.com}]",
                "kind: component\nname: a\nname: b",
                "- not a mapping")) {
            var r = CatalogParser.parse("f.yaml", doc);
            assertTrue(r.entities().isEmpty(), doc);
            assertFalse(r.problems().isEmpty(), doc);
        }
    }

    @Test
    void refusesAnythingThatLooksLikeACredential() {
        for (String doc : List.of(
                "kind: resource\nname: a\nattributes: {password: hunter2}",
                "kind: resource\nname: a\nattributes: {apiKey: x}",
                "kind: resource\nname: a\nattributes: {parUrl: x}",
                "kind: resource\nname: a\nattributes: {url: 'postgres://admin:s3cret@db:5432/x'}",
                "kind: resource\nname: a\ndescription: '-----BEGIN EC PRIVATE KEY----- abc'",
                "kind: resource\nname: a\nattributes: {upload: 'https://objectstorage.example.com/p/AbCdEfGhIjKlMnOpQrStUvWx/n/ns/b/aio-backups/o/'}")) {
            var r = CatalogParser.parse("f.yaml", doc);
            assertTrue(r.entities().isEmpty(), doc);
            assertTrue(r.problems().stream().anyMatch(p -> p.message().contains("credential")), doc);
        }
        assertTrue(CatalogParser.parse("f.yaml", "kind: resource\nname: a\nattributes: {url: 'https://example.com/a:b'}").problems().isEmpty());
    }

    @Test
    void declaredDetailsOverlayDerivedEntitiesAndRelationsResolve() {
        Entity derived = new Entity(Kind.COMPONENT, "sarvaikam");
        derived.sources.add("aio");
        derived.attr("repository", "satrishabh/sarvaikam").relate(RelationType.DEPLOYED_TO, "environment:dev");
        Entity dev = new Entity(Kind.ENVIRONMENT, "dev");
        dev.sources.add("aio");
        var files = CatalogParser.parse("catalog/a.yaml", """
                kind: component
                name: sarvaikam
                title: Sarvaikam app
                owner: sarvaikam
                relations: {dependsOn: [resource:db]}
                ---
                kind: group
                name: sarvaikam
                ---
                kind: resource
                name: db
                owner: sarvaikam
                """);
        CatalogGraph g = CatalogGraph.build(List.of(derived, dev), files.entities(), files.problems());
        Entity merged = g.entities().get("component:sarvaikam");
        assertEquals("Sarvaikam app", merged.title);
        assertEquals("satrishabh/sarvaikam", merged.attributes.get("repository"));
        assertEquals(Set.of("aio", "catalog/a.yaml"), merged.sources);
        assertEquals(Set.of("deployedTo environment:dev", "dependsOn resource:db", "ownedBy group:sarvaikam"),
                Set.copyOf(g.outgoing("component:sarvaikam").stream().map(r -> r.type() + " " + r.target()).toList()));
        assertTrue(g.problems().isEmpty(), g.problems().toString());
    }

    @Test
    void reportsDuplicatesAndDanglingRefs() {
        var a = CatalogParser.parse("catalog/a.yaml", "kind: component\nname: x\nrelations: {dependsOn: [resource:missing]}");
        var b = CatalogParser.parse("catalog/b.yaml", "kind: component\nname: x");
        Entity derived = new Entity(Kind.COMPONENT, "y");
        derived.relate(RelationType.DEPLOYED_TO, "environment:nowhere");
        CatalogGraph g = CatalogGraph.build(List.of(derived), concat(a.entities(), b.entities()), List.of());
        List<Problem> p = g.problems();
        assertTrue(p.stream().anyMatch(x -> x.severity().equals("error") && x.message().contains("already declared in catalog/a.yaml")), p.toString());
        assertTrue(p.stream().anyMatch(x -> x.severity().equals("error") && x.message().contains("resource:missing")), p.toString());
        assertTrue(p.stream().anyMatch(x -> x.severity().equals("warning") && x.message().contains("environment:nowhere")), p.toString());
        assertTrue(g.relations().isEmpty());
    }

    @Test
    void impactFollowsHowFailuresPropagate() {
        var r = CatalogParser.parse("catalog/a.yaml", """
                kind: resource
                name: vm
                ---
                kind: cluster
                name: core
                relations: {runsOn: [resource:vm]}
                ---
                kind: resource
                name: db
                relations: {runsOn: [cluster:core], backsUpTo: [resource:backups]}
                ---
                kind: resource
                name: backups
                ---
                kind: system
                name: shop
                ---
                kind: component
                name: api
                system: shop
                relations: {dependsOn: [resource:db]}
                ---
                kind: hostname
                name: shop.example.com
                relations: {routesTo: [component:api]}
                """);
        CatalogGraph g = CatalogGraph.build(List.of(), r.entities(), r.problems());
        assertTrue(g.problems().stream().noneMatch(p -> p.severity().equals("error")), g.problems().toString());
        var affected = g.impact("resource:vm");
        assertEquals(List.of("cluster:core", "resource:db", "component:api", "system:shop", "hostname:shop.example.com"),
                affected.stream().map(CatalogGraph.Affected::ref).toList());
        assertEquals(List.of("resource:vm", "cluster:core", "resource:db", "component:api"), affected.get(2).path());
        assertTrue(g.impact("resource:backups").isEmpty(), "a backup target failing does not take the database down");
        assertTrue(g.impact("hostname:shop.example.com").isEmpty());
    }

    @Test
    void viewShowsOwnEntitiesInFullAndNeighboursAsSummaries() {
        var r = CatalogParser.parse("catalog/a.yaml", """
                kind: resource
                name: db
                attributes: {namespace: data}
                ---
                kind: component
                name: mine
                attributes: {repository: me/mine}
                relations: {dependsOn: [resource:db]}
                ---
                kind: component
                name: theirs
                relations: {dependsOn: [resource:db]}
                """);
        CatalogGraph v = CatalogGraph.build(List.of(), r.entities(), r.problems()).view(Set.of("component:mine"));
        assertEquals(Set.of("component:mine", "resource:db"), v.entities().keySet());
        assertEquals("me/mine", v.entities().get("component:mine").attributes.get("repository"));
        assertTrue(v.entities().get("resource:db").attributes.isEmpty());
        assertEquals(1, v.relations().size());
    }

    @Test
    void derivedNamesAreAlwaysValid() {
        assertEquals("docgen", CatalogService.slug("DocGen"));
        assertEquals("shop.example.com--api", CatalogService.slug("shop.example.com--/api"));
        assertEquals("unnamed", CatalogService.slug("___"));
        assertTrue(CatalogService.slug("x".repeat(80) + "-y").matches(CatalogModel.NAME_PATTERN));
        assertEquals("sarvaikam", CatalogService.tenant("image: {tag: a}\ntenant: sarvaikam\n"));
        assertNull(CatalogService.tenant("tenant: ''"));
    }

    /** The repository's own catalog/ files must parse, have no duplicates and no dangling refs. */
    @Test
    void repositoryCatalogIsValid() throws Exception {
        Path dir = Path.of("../../catalog");
        if (!Files.isDirectory(dir)) return;
        List<Entity> entities = new ArrayList<>();
        List<Problem> problems = new ArrayList<>();
        try (Stream<Path> files = Files.list(dir)) {
            for (Path f : files.filter(p -> p.toString().endsWith(".yaml")).sorted().toList()) {
                var r = CatalogParser.parse("catalog/" + f.getFileName(), Files.readString(f));
                entities.addAll(r.entities());
                problems.addAll(r.problems());
            }
        }
        assertFalse(entities.isEmpty());
        CatalogGraph g = CatalogGraph.build(List.of(), entities, problems);
        List<Problem> errors = g.problems().stream().filter(p -> p.severity().equals("error")).toList();
        assertEquals(List.of(), errors);
        assertEquals(List.of(), g.problems().stream().filter(p -> p.message().equals("no owner")).toList());
    }

    private static <T> List<T> concat(List<T> a, List<T> b) {
        List<T> out = new ArrayList<>(a);
        out.addAll(b);
        return out;
    }
}
