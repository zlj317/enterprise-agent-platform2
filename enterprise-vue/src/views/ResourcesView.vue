<!--
  超级管理员资源浏览器。每个资源键都对应后端固定注册项；
  用户不能提交任意表名，接口仍会执行权限校验。
-->
<template>
<div>
  <PageHeader :title="t('resources.title')" :subtitle="t('resources.subtitle')">
    <template #actions>
      <el-tag effect="plain" type="info">{{ t('roles.SUPER_ADMIN') }}</el-tag>
    </template>
  </PageHeader>
  <el-input v-model="keyword" :placeholder="t('resources.search')" clearable class="resource-search" />
  <select v-model="selectedKey" class="resource-selector">
    <option v-for="entry in filteredGroups.flatMap(group => group.items)" :key="entry.key" :value="entry.key">
      {{ entry.label }}
    </option>
  </select>
  <p class="muted resource-description">{{ selected.description }}</p>
  <!-- 切换资源时重新挂载组件，避免旧表单状态和推断列泄漏到新资源。 -->
  <ResourceManager
    :key="selected.key"
    :resource="selected.key"
    :id-key="selected.idKey"
    :fields="selected.fields || []"
    :columns="selected.columns || []"
    :editable="!selected.readOnly"
    :deletable="!selected.readOnly"
    :creatable="!selected.readOnly"
  />
</div>
</template>

<script setup lang="ts">
/** 配置通用管理增删改查组件的静态资源目录。 */
import { computed, ref } from 'vue'
import { useI18n } from 'vue-i18n'
import PageHeader from '../components/PageHeader.vue'
import ResourceManager, { type ResourceColumn, type ResourceField } from '../components/ResourceManager.vue'

/** 资源目录项同时包含稳定 API 键、双语 key 和可选表单/表格元数据。 */
interface ResourceItem {
  key: string
  idKey: string
  labelKey: string
  descriptionKey: string
  fields?: ResourceField[]
  columns?: ResourceColumn[]
  readOnly?: boolean
}

const { t } = useI18n()
const keyword = ref('')
// 资源键保持后端白名单原名，显示名称与描述由翻译包提供。
const selectedKey = ref('tenants')
const commonFields = [{ key: 'name', label: 'common.name' }]

/** 生成稳定枚举值到翻译 key 的下拉选项。 */
function options(group: string, values: string[]) {
  return values.map(value => ({ label: `resources.enums.${group}.${value}`, value }))
}
/** 为仅提供简单名称字段的资源保留兼容性的备用字段结构。 */
function item(key: string, idKey: string, extra: Pick<ResourceItem, 'fields' | 'columns' | 'readOnly'> = {}): ResourceItem {
  return { key, idKey, labelKey: `resources.items.${key}`, descriptionKey: `resources.descriptions.${key}`, ...extra }
}
/** 表格列只保存稳定字段名与翻译 key。 */
function column(prop: string, label: string, width?: number) {
  return { prop, label, ...(width ? { width } : { minWidth: 160 }) }
}

// 这里仅定义界面元数据；实际的表名和字段白名单由后端 ResourceController 管理。
const groups = [
  {
    nameKey: 'resources.identity',
    items: [
      item('tenants', 'tenant_id', {
        fields: [
          { key: 'tenant_code', label: 'fields.tenant_code' }, { key: 'tenant_name', label: 'fields.tenant_name' },
          { key: 'plan_level', label: 'fields.plan_level', type: 'select', options: options('plans', ['ENTERPRISE', 'PROFESSIONAL', 'STANDARD']) },
          { key: 'sla_level', label: 'fields.sla_level', type: 'select', options: options('slas', ['STANDARD', 'GOLD', 'PLATINUM']) },
          { key: 'monthly_token_limit', label: 'fields.monthly_token_limit', type: 'number' },
          { key: 'qps_limit', label: 'fields.qps_limit', type: 'number' },
          { key: 'storage_limit_mb', label: 'fields.storage_limit_mb', type: 'number' },
          { key: 'status', label: 'fields.enabled', type: 'switch' }
        ],
        columns: [column('tenant_name', 'common.tenant', 180), column('tenant_code', 'common.code', 150), column('plan_level', 'fields.plan_level', 120), column('status', 'common.status', 100)]
      }),
      item('orgs', 'org_id', {
        fields: [{ key: 'org_name', label: 'fields.org_name' }, { key: 'credit_code', label: 'fields.credit_code' }, { key: 'parent_org_id', label: 'fields.parent_org_id', type: 'number' }, { key: 'status', label: 'fields.enabled', type: 'switch' }],
        columns: [column('org_name', 'fields.org_name', 200), column('credit_code', 'fields.credit_code', 180), column('status', 'common.status', 110)]
      }),
      item('depts', 'dept_id', {
        fields: [{ key: 'dept_name', label: 'fields.dept_name' }, { key: 'org_id', label: 'fields.org_id', type: 'number' }, { key: 'parent_id', label: 'fields.parent_id', type: 'number' }, { key: 'dept_path', label: 'fields.dept_path' }, { key: 'status', label: 'fields.enabled', type: 'switch' }],
        columns: [column('dept_name', 'fields.dept_name', 180), column('dept_path', 'fields.dept_path', 240), column('status', 'common.status', 100)]
      }),
      item('users', 'user_id', {
        fields: [{ key: 'username', label: 'fields.username' }, { key: 'password', label: 'fields.password', type: 'password' }, { key: 'display_name', label: 'fields.display_name' }, { key: 'email', label: 'fields.email' }, { key: 'phone', label: 'fields.phone' }, { key: 'position', label: 'fields.position' }, { key: 'account_source', label: 'fields.account_source', type: 'select', options: options('accountSources', ['LOCAL', 'SSO', 'OAUTH']) }, { key: 'status', label: 'fields.enabled', type: 'switch' }],
        columns: [column('display_name', 'common.user', 170), column('username', 'fields.username', 140), column('email', 'fields.email', 190), column('status', 'common.status', 100)]
      }),
      item('groups', 'group_id', {
        fields: [{ key: 'group_name', label: 'fields.group_name' }, { key: 'group_type', label: 'fields.group_type', type: 'select', options: options('groupTypes', ['STATIC', 'DYNAMIC']) }, { key: 'match_rule', label: 'fields.match_rule', type: 'json' }, { key: 'status', label: 'fields.enabled', type: 'switch' }],
        columns: [column('group_name', 'fields.group_name', 190), column('group_type', 'common.type', 120), column('status', 'common.status', 100)]
      }),
      item('roles', 'role_id', {
        fields: [{ key: 'role_code', label: 'fields.role_code' }, { key: 'role_name', label: 'fields.role_name' }, { key: 'role_type', label: 'fields.role_type', type: 'select', options: options('roleTypes', ['SYSTEM', 'BUILTIN', 'CUSTOM']) }, { key: 'data_scope_default', label: 'fields.data_scope_default', type: 'select', options: options('dataScopes', ['ALL', 'ORG', 'DEPT', 'SELF']) }, { key: 'status', label: 'fields.enabled', type: 'switch' }],
        columns: [column('role_name', 'roles.default', 170), column('role_code', 'common.code', 160), column('data_scope_default', 'fields.data_scope_default', 120), column('status', 'common.status', 100)]
      }),
      item('data-scopes', 'scope_id', {
        fields: [{ key: 'role_id', label: 'fields.role_id', type: 'number' }, { key: 'scope_type', label: 'fields.scope_type' }, { key: 'scope_value', label: 'fields.scope_value', type: 'json' }],
        columns: [column('scope_id', 'fields.scope_id', 160), column('role_id', 'roles.default', 130), column('scope_type', 'common.type', 140), column('scope_value', 'fields.scope_value', 220)]
      })
    ]
  },
  {
    nameKey: 'resources.governance',
    items: [
      item('quotas', 'quota_id', {
        fields: [{ key: 'scope_level', label: 'fields.scope_level', type: 'select', options: options('scopeLevels', ['TENANT', 'ORG', 'USER']) }, { key: 'monthly_token_limit', label: 'fields.monthly_token_limit', type: 'number' }, { key: 'qps_limit', label: 'fields.qps_limit', type: 'number' }, { key: 'concurrent_run_limit', label: 'fields.concurrent_run_limit', type: 'number' }, { key: 'exceed_policy', label: 'fields.exceed_policy', type: 'select', options: options('exceedPolicies', ['BLOCK', 'WARN', 'THROTTLE']) }, { key: 'status', label: 'fields.enabled', type: 'switch' }]
      }),
      item('approvals', 'approval_id'), item('approval-nodes', 'node_id'), item('tool-grants', 'grant_id'),
      item('export-logs', 'log_id', { readOnly: true }), item('bills', 'bill_id', { readOnly: true }),
      item('changes', 'change_id'), item('webhooks', 'webhook_id'),
      item('oauth-clients', 'client_id', {
        fields: [{ key: 'client_name', label: 'fields.client_name' }, { key: 'client_code', label: 'fields.client_code' }, { key: 'client_secret', label: 'fields.client_secret', type: 'password' }, { key: 'grant_types', label: 'fields.grant_types' }, { key: 'scopes', label: 'fields.scopes', type: 'textarea' }, { key: 'status', label: 'fields.enabled', type: 'switch' }],
        columns: [column('client_name', 'fields.client_name', 180), column('client_code', 'common.code', 150), column('grant_types', 'fields.grant_types', 160), column('client_secret', 'fields.client_secret', 120), column('status', 'common.status', 100)]
      }),
      item('dicts', 'dict_id'), item('lifecycle-policies', 'policy_id'), item('dr-plans', 'plan_id'), item('compliance-items', 'item_id')
    ]
  },
  {
    nameKey: 'resources.agent',
    items: [
      item('apps', 'app_id'), item('app-tools', 'id'), item('messages', 'msg_id', { readOnly: true }),
      item('token-usage', 'usage_id', { readOnly: true }), item('tool-logs', 'log_id', { readOnly: true }),
      item('app-versions', 'version_id'), item('prompt-templates', 'template_id'), item('prompt-versions', 'version_id'),
      item('prompt-fragments', 'fragment_id'), item('prompt-experiments', 'experiment_id'), item('mcp-servers', 'server_id'),
      item('tools', 'tool_id'), item('sessions', 'session_id', { readOnly: true }), item('runs', 'run_id', { readOnly: true }),
      item('workflow-tasks', 'task_id', { readOnly: true }), item('memories', 'memory_id'), item('datasets', 'dataset_id'),
      item('documents', 'doc_id'), item('chunks', 'chunk_id'), item('archive-logs', 'archive_id', { readOnly: true }),
      item('models', 'model_id'), item('model-routes', 'route_id'), item('eval-cases', 'case_id'),
      item('eval-runs', 'eval_run_id'), item('eval-results', 'result_id'), item('risk-rules', 'rule_id'), item('risk-hits', 'hit_id', { readOnly: true })
    ]
  }
]

// 目录文案在计算属性中解析，确保搜索、分组和当前资源都随语言即时刷新。
const localizedGroups = computed(() => groups.map(group => ({
  ...group,
  name: t(group.nameKey),
  items: group.items.map(entry => ({ ...entry, label: t(entry.labelKey), description: t(entry.descriptionKey) }))
})))
// 本地目录搜索同时匹配当前语言的名称、描述和稳定资源键。
const filteredGroups = computed(() => {
  const query = keyword.value.trim().toLowerCase()
  return localizedGroups.value.map(group => ({
    ...group,
    items: group.items.filter(entry => !query || `${entry.label} ${entry.description} ${entry.key}`.toLowerCase().includes(query))
  })).filter(group => group.items.length)
})
// 当前资源始终从原始注册项解析，避免搜索过滤后选中项丢失。
const selected = computed(() => localizedGroups.value.flatMap(group => group.items).find(entry => entry.key === selectedKey.value) || localizedGroups.value[0].items[0])
</script>
