package com.aio.platform.web;

import com.aio.platform.domain.Project;
import com.aio.platform.repo.ProjectRepo;
import com.aio.platform.service.Tenancy;
import com.aio.platform.service.TenantNamespaces;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.core.user.OAuth2User;
import org.springframework.web.bind.annotation.*;

/** Tenants and their dedicated namespaces (admin-only in SecurityConfig; docs/TENANT-ISOLATION.md §6). */
@RestController
@RequestMapping("/api/tenants")
public class TenantsController {
    private final ProjectRepo projects;
    private final Tenancy tenancy;
    private final TenantNamespaces namespaces;

    public TenantsController(ProjectRepo projects, Tenancy tenancy, TenantNamespaces namespaces) {
        this.projects = projects;
        this.tenancy = tenancy;
        this.namespaces = namespaces;
    }

    /** Tenants seen in projects (or configured as dedicated), with their projects. */
    @GetMapping
    public List<Map<String, Object>> list() {
        Map<String, List<String>> byTenant = new TreeMap<>();
        tenancy.dedicatedTenants().forEach(t -> byTenant.put(t, new java.util.ArrayList<>()));
        for (Project p : projects.findAll())
            if (p.tenant != null) byTenant.computeIfAbsent(p.tenant, k -> new java.util.ArrayList<>()).add(p.name);
        return byTenant.entrySet().stream().map(e -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("tenant", e.getKey());
            m.put("dedicated", tenancy.dedicated(e.getKey()));
            m.put("projects", e.getValue().stream().sorted().toList());
            return m;
        }).toList();
    }

    @PostMapping("/sync")
    public Map<String, Object> sync() {
        return Map.of("changed", namespaces.sync());
    }

    @GetMapping("/{tenant}/plan")
    public TenantNamespaces.Plan plan(@PathVariable String tenant) {
        return namespaces.plan(tenant);
    }

    @PostMapping("/{tenant}/apply")
    public Map<String, Object> apply(@PathVariable String tenant, @AuthenticationPrincipal OAuth2User user) {
        return namespaces.apply(tenant, Me.login(user));
    }
}
