package com.aio.platform.catalog;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.aio.platform.catalog.CatalogModel.Entity;
import com.aio.platform.catalog.CatalogModel.Kind;
import com.aio.platform.catalog.CatalogModel.RelationType;
import com.aio.platform.config.AppProperties;
import com.aio.platform.domain.Project;
import com.aio.platform.repo.AttachedServiceRepo;
import com.aio.platform.repo.ClusterRecordRepo;
import com.aio.platform.repo.DomainRepo;
import com.aio.platform.repo.ProjectRepo;
import com.aio.platform.service.EnvironmentRegistry;
import com.aio.platform.service.GitHubClient;
import com.aio.platform.service.GitOpsService;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;

class CatalogDriftTest {

    private static Entity derived(Kind kind, String name) {
        Entity e = new Entity(kind, name);
        e.sources.add("aio");
        return e;
    }

    private static Map<String, CatalogDrift.Item> byRef(List<CatalogDrift.Item> items) {
        return items.stream().collect(Collectors.toMap(i -> i.kind() + " " + i.ref(), i -> i));
    }

    @Test
    void reportsWhereTheFilesAndAioDisagree() {
        Entity dev = derived(Kind.ENVIRONMENT, "dev");
        Entity fresh = derived(Kind.COMPONENT, "fresh");           // onboarded, nobody declared it
        fresh.tenant = "tenant:sarvaikam";
        fresh.relate(RelationType.DEPLOYED_TO, "environment:dev");
        Entity old = derived(Kind.COMPONENT, "old");               // declared deprecated, still deployed
        old.relate(RelationType.DEPLOYED_TO, "environment:dev");
        Entity shop = derived(Kind.COMPONENT, "shop");
        Entity host = derived(Kind.HOSTNAME, "shop.example.com");  // AIO routes it to shop, the file says old
        host.relate(RelationType.ROUTES_TO, "component:shop");
        Entity tenant = derived(Kind.TENANT, "sarvaikam");
        var files = CatalogParser.parse("catalog/a.yaml", """
                kind: group
                name: sarvaikam
                ---
                kind: system
                name: sarvaikam
                owner: sarvaikam
                ---
                kind: component
                name: old
                owner: sarvaikam
                lifecycle: deprecated
                ---
                kind: component
                name: shop
                owner: sarvaikam
                ---
                kind: component
                name: gone
                owner: sarvaikam
                ---
                kind: component
                name: elsewhere
                owner: sarvaikam
                relations: {runsOn: [cluster:other]}
                ---
                kind: cluster
                name: other
                owner: sarvaikam
                ---
                kind: hostname
                name: shop.example.com
                relations: {routesTo: [component:old]}
                """);
        assertEquals(List.of(), files.problems());
        CatalogGraph g = CatalogGraph.build(List.of(dev, fresh, old, shop, host, tenant), files.entities(), List.of());

        var items = byRef(CatalogDrift.check(g));
        assertEquals(java.util.Set.of("undeclared component:fresh", "deprecated-deployed component:old",
                "orphaned component:gone", "multi-route hostname:shop.example.com"), items.keySet(), items.toString());
        assertTrue(items.get("deprecated-deployed component:old").message().contains("environment:dev"));
        // the suggestion is valid catalog YAML with the tenant's group as owner
        String suggestion = items.get("undeclared component:fresh").suggestion();
        assertTrue(suggestion.contains("owner: sarvaikam") && suggestion.contains("system: sarvaikam"), suggestion);
        var parsed = CatalogParser.parse("catalog/new.yaml", suggestion);
        assertEquals(List.of(), parsed.problems());
        assertEquals("component:fresh", parsed.entities().get(0).ref());
    }

    @Test
    void suggestionUsesPlaceholdersWhenTheTenantHasNoGroup() {
        Entity e = derived(Kind.COMPONENT, "x");
        CatalogGraph g = CatalogGraph.build(List.of(e), List.of(), List.of());
        String s = CatalogDrift.check(g).get(0).suggestion();
        assertTrue(s.contains("owner: <group>") && s.contains("system: <system>"), s);
    }

    @Test
    void catalogErrorsAreDrift() {
        var a = CatalogParser.parse("catalog/a.yaml", "kind: component\nname: x\nowner: g\nrelations: {runsOn: [cluster:nope]}");
        CatalogGraph g = CatalogGraph.build(List.of(), a.entities(), List.of());
        assertTrue(CatalogDrift.check(g).stream().anyMatch(i -> i.kind().equals("error")));
    }

    @Test
    void anOnboardedProjectRebuildsTheCatalogWithoutWaitingForTheTtl() {
        ProjectRepo projects = mock(ProjectRepo.class);
        AppProperties props = mock(AppProperties.class, Answers.RETURNS_DEEP_STUBS);
        GitHubClient github = mock(GitHubClient.class);
        when(github.listFiles(any(), any(), any(), any())).thenReturn(List.of());
        EnvironmentRegistry envs = mock(EnvironmentRegistry.class);
        var service = new CatalogService(github, props, projects, envs, mock(ClusterRecordRepo.class), mock(DomainRepo.class),
                mock(AttachedServiceRepo.class), mock(GitOpsService.class));
        List<Project> rows = new ArrayList<>();
        when(projects.findAll()).thenAnswer(i -> List.copyOf(rows));

        CatalogGraph first = service.graph();
        assertSame(first, service.graph(), "unchanged projects reuse the cache");
        assertFalse(first.entities().containsKey("component:shop"));

        Project p = new Project();
        p.id = 7L;
        p.name = "shop";
        rows.add(p);
        CatalogGraph second = service.graph();
        assertNotSame(first, second);
        assertTrue(second.entities().containsKey("component:shop"));

        rows.clear();
        assertFalse(service.graph().entities().containsKey("component:shop"), "a deleted project leaves at once too");
    }
}
