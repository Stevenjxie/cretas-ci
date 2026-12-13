-- B411: only inherited cells follow these platform defaults. Never materialize factory overrides.
-- V20261030_14 changed updated_at for three seed rows, so timestamps alone cannot identify edits.
UPDATE platform_role_permissions AS p
   SET permission_level = 'r', updated_at = NOW()
 WHERE p.role_code = 'finance_manager'
   AND p.module_code IN ('procurement', 'sales', 'inventory', 'production')
   AND p.permission_level = '-'
   AND p.deleted_at IS NULL
   AND p.updated_by IS NULL
   AND NOT EXISTS (
       SELECT 1 FROM platform_role_permission_audit AS a
        WHERE a.role_code = p.role_code AND a.module_code = p.module_code
   );
