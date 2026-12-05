-- Applied by restore-postgres.sh to the NEW (Oracle) database only. One transaction.
BEGIN;
SET search_path = aio_platform;
INSERT INTO clusters (name, cloud, server, base_domain, ingress_ip, ingress_class, ingress_controller, issuer, tls,
                      status, created_by)
VALUES ('oracle', 'onprem', 'https://kubernetes.default.svc', '__PUBLIC_IP__.nip.io', '__PUBLIC_IP__', 'aio-core',
        'traefik', 'letsencrypt-azure', false, 'Connected', 'oracle-migration')
ON CONFLICT (name) DO UPDATE SET base_domain = EXCLUDED.base_domain, ingress_ip = EXCLUDED.ingress_ip,
    ingress_class = EXCLUDED.ingress_class, ingress_controller = EXCLUDED.ingress_controller;
UPDATE environments SET cluster = 'oracle';
-- ScaleSafe stays out of the Oracle core (it has its own migration plan): without these rows AIO creates no Argo CD
-- apps for it. Its GitOps values files stay in git, so OrphanAppSweeper leaves any ScaleSafe app alone. Its rows
-- remain in the AKS database and in the dump.
DELETE FROM projects WHERE name LIKE 'scalesafe%';
SELECT name, cluster FROM environments ORDER BY position;
SELECT count(*) AS projects_on_oracle FROM projects;
COMMIT;
