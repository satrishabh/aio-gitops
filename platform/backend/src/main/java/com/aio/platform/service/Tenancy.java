package com.aio.platform.service;

import com.aio.platform.domain.Project;
import java.util.Arrays;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Which tenants have dedicated namespaces (docs/TENANT-ISOLATION.md §6). Projects of a dedicated tenant deploy into
 * {@code <env namespace>-<tenant>} (e.g. {@code dev-sandbox}) under the Argo CD project {@code apps-<tenant>}, whose
 * destinations are only those namespaces. Every other project stays in the shared env namespace under {@code apps}.
 * Configured by {@code app.tenancy.dedicated} (AIO_DEDICATED_TENANTS, comma-separated); empty by default.
 */
@Component
public class Tenancy {
    static final Pattern LABEL = Pattern.compile("[a-z0-9]([-a-z0-9]{0,61}[a-z0-9])?");
    private static volatile Tenancy current;

    private final Set<String> dedicated;

    public Tenancy(@Value("${app.tenancy.dedicated:}") String dedicated) {
        Set<String> set = new TreeSet<>();
        for (String t : Arrays.stream((dedicated == null ? "" : dedicated).split(",")).map(String::trim).toList()) {
            if (t.isEmpty()) continue;
            if (!LABEL.matcher(t).matches()) throw new IllegalArgumentException("app.tenancy.dedicated: invalid tenant '" + t + "'");
            set.add(t);
        }
        this.dedicated = Set.copyOf(set);
        current = this;
    }

    static Tenancy current() {
        return current;
    }

    public Set<String> dedicatedTenants() {
        return dedicated;
    }

    public boolean dedicated(String tenant) {
        return tenant != null && dedicated.contains(tenant);
    }

    /** The project's tenant when that tenant has dedicated namespaces, else null. */
    public String dedicatedTenantOf(Project p) {
        return p != null && dedicated(p.tenant) ? p.tenant : null;
    }

    /** {@code dev} + {@code sandbox} -> {@code dev-sandbox}; a namespace name is at most 63 characters. */
    public static String namespace(String envNamespace, String tenant) {
        String ns = envNamespace + "-" + tenant;
        if (ns.length() > 63) throw new IllegalArgumentException("namespace " + ns + " is longer than 63 characters");
        return ns;
    }

    public static String argoProject(String tenant) {
        return "apps-" + tenant;
    }

    /** Argo CD project for the project's apps: {@code apps-<tenant>} for dedicated tenants, else the default. */
    public String argoProjectFor(Project p, String defaultProject) {
        String t = dedicatedTenantOf(p);
        return t == null ? defaultProject : argoProject(t);
    }
}
