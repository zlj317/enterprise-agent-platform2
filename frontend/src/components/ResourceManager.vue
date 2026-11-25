<template>
  <!--
    可复用的管理台增删改查界面。租户隔离、字段校验、权限、密钥脱敏和软删除
    仍由后端最终裁决；本组件只整理浏览器展示数据，不把客户端状态当作可信凭据。
  -->
  <div>
    <div class="table-card el-card">
      <div class="table-toolbar">
        <!-- load() 只获取有上限的演示数据页，因此搜索刻意在浏览器本地执行。 -->
        <div class="toolbar">
          <div class="toolbar-left">
            <el-input v-model="keyword" class="search-input" clearable :placeholder="t('common.searchRecords')" :prefix-icon="Search" @keyup.enter="load" />
            <el-button :loading="loading" @click="load">{{ t('common.refresh') }}</el-button>
          </div>
          <!-- 父页面可在此插入资源专属的批量操作或导出按钮。 -->
          <div class="toolbar-right">
            <slot name="toolbar-actions" />
            <el-button v-if="creatable" type="primary" :icon="Plus" @click="openCreate">{{ t('common.newRecord') }}</el-button>
          </div>
        </div>
      </div>
      <!-- 列插槽允许业务页面将单元格渲染为状态标签、链接或格式化内容。 -->
      <el-table v-loading="loading" :data="pagedRecords" stripe style="width: 100%">
        <el-table-column v-for="column in displayColumns" :key="column.prop" :prop="column.prop" :label="column.label" :width="column.width" :min-width="column.minWidth || 150" show-overflow-tooltip>
          <template #default="{ row }">
            <slot :name="column.prop" :row="row">{{ formatCell(row[column.prop]) }}</slot>
          </template>
        </el-table-column>
        <!-- 宽表横向滚动时将行操作固定在右侧，避免常用按钮离开可视区域。 -->
        <el-table-column v-if="editable || deletable || $slots.actions" :label="t('common.actions')" width="190" fixed="right">
          <template #default="{ row }">
            <slot name="actions" :row="row" />
            <el-button v-if="editable" link type="primary" @click="openEdit(row)">{{ t('common.edit') }}</el-button>
            <el-button v-if="deletable" link type="danger" @click="remove(row)">{{ t('common.delete') }}</el-button>
          </template>
        </el-table-column>
      </el-table>
      <!-- 分页只切片已加载的记录，不会额外发起后端分页请求。 -->
      <div class="pager">
        <el-pagination v-model:current-page="page" v-model:page-size="pageSize" :total="filteredRecords.length" :page-sizes="[10,20,50,100]" layout="total, sizes, prev, pager, next" />
      </div>
    </div>

    <!--
      同一个抽屉同时处理新建和编辑。显式字段配置生成易用表单；未配置字段时
      退回原始 JSON 编辑器，使新增资源无需先修改前端组件。
    -->
    <el-drawer v-model="drawerVisible" :title="editing ? t('common.editRecord') : t('common.newRecord')" size="520px">
      <el-form label-position="top" :model="form">
        <template v-if="fields.length">
          <div class="form-grid">
            <!-- 文本域、JSON 等宽控件独占一行，紧凑控件与其他字段并排显示。 -->
            <el-form-item v-for="field in fields" :key="field.key" :label="localizeLabel(field.label)" :class="{ 'span-2': ['textarea','json','password'].includes(field.type || 'text') }">
              <el-select v-if="field.type === 'select'" v-model="form[field.key]" clearable style="width: 100%" :placeholder="localizeText(field.placeholder)">
                <el-option v-for="option in field.options || []" :key="String(option.value)" :label="localizeLabel(option.label)" :value="option.value" />
              </el-select>
              <el-switch v-else-if="field.type === 'switch'" v-model="form[field.key]" :active-value="1" :inactive-value="0" />
              <!-- 普通数值可使用数字步进器；64 位 ID 不走 Number 转换以避免精度丢失。 -->
              <el-input-number v-else-if="field.type === 'number' && !isIdField(field)" v-model="form[field.key]" :min="field.min" :max="field.max" :step="field.step || 1" style="width: 100%" />
              <!-- Snowflake ID 始终以文本编辑，避免 JavaScript Number 丢失 64 位整数精度。 -->
              <el-input v-else-if="isIdField(field)" v-model="form[field.key]" inputmode="numeric" :placeholder="field.placeholder ? localizeText(field.placeholder) : t('common.numericId')" />
              <el-input v-else-if="field.type === 'textarea'" v-model="form[field.key]" type="textarea" :rows="5" :placeholder="localizeText(field.placeholder)" />
              <el-input v-else-if="field.type === 'json'" v-model="form[field.key]" type="textarea" :rows="7" class="mono" placeholder='{"key":"value"}' />
              <el-input v-else v-model="form[field.key]" :type="field.type === 'password' ? 'password' : 'text'" :placeholder="localizeText(field.placeholder)" :show-password="field.type === 'password'" />
            </el-form-item>
          </div>
        </template>
        <!-- 未配置字段的资源使用 JSON 编辑器，避免静默遗漏新表字段。 -->
        <el-form-item v-else :label="t('common.recordJson')">
          <el-input v-model="jsonForm" type="textarea" :rows="16" class="mono" placeholder='{"field":"value"}' />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="drawerVisible = false">{{ t('common.cancel') }}</el-button>
        <el-button type="primary" :loading="saving" @click="save">{{ t('common.saveRecord') }}</el-button>
      </template>
    </el-drawer>
  </div>
</template>

<script setup lang="ts">
/**
 * 管理资源目录使用的通用表格组件。
 *
 * 安全说明：隐藏列或从 JSON 中移除字段只是界面层防护。
 * ResourceController 会在服务端再次检查资源归属、保留字段和密钥信息。
 */
import { computed, reactive, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Plus, Search } from '@element-plus/icons-vue'
import { api } from '../api/http'

/** 描述一个可编辑字段以及用于渲染该字段的输入控件。 */
export interface ResourceField {
  /** 提交给 API 的 JSON 属性名。 */
  key: string
  /** 展示给用户的表单标签。 */
  label: string
  /** 输入控件类型；未指定时使用普通文本框。 */
  type?: 'text' | 'password' | 'number' | 'select' | 'switch' | 'textarea' | 'json'
  /** 下拉控件允许选择的选项。 */
  options?: { label: string; value: any }[]
  /** 仅用于界面展示的元数据；最终校验仍由后端执行。 */
  required?: boolean
  placeholder?: string
  /** 浏览器端数值提示；API 限定的边界可能更严格。 */
  min?: number
  max?: number
  step?: number
}
/** 描述一个表格列；同名插槽可自定义该列的单元格内容。 */
export interface ResourceColumn {
  /** Element Plus 渲染时读取的行属性名。 */
  prop: string
  label: string
  width?: number
  minWidth?: number
}

/**
 * resource 是服务端注册表键，不是由用户传入的原始表名。
 * 数组默认值使用工厂函数创建，避免不同组件实例共享可变数组。
 */
const props = withDefaults(defineProps<{
  resource: string
  idKey?: string
  title?: string
  fields?: ResourceField[]
  columns?: ResourceColumn[]
  creatable?: boolean
  editable?: boolean
  deletable?: boolean
}>(), {
  idKey: 'id',
  fields: () => [],
  columns: () => [],
  creatable: true,
  editable: true,
  deletable: true
})

// 资源注册表是动态的，因此记录结构刻意保持宽松类型。
const records = ref<any[]>([])
// 搜索词先去空格并忽略大小写，再在浏览器内筛选已加载记录。
const keyword = ref('')
// 列表加载与表单保存使用独立标志，避免保存遮罩误隐藏表格加载状态。
const loading = ref(false)
const saving = ref(false)
// 记录或搜索词变化时，本地分页结果会由计算属性自动重算。
const page = ref(1)
const pageSize = ref(20)
// 抽屉状态与 currentId 共同区分 POST 新建和 PUT 更新。
const drawerVisible = ref(false)
const editing = ref(false)
const currentId = ref<any>(null)
// 字段表单与 JSON 编辑器共用 save() 中的载荷规范化流程。
const form = reactive<Record<string, any>>({})
const jsonForm = ref('{}')
// 这些密钥字段不会出现在自动列或原始 JSON 编辑器中，作为界面层安全防护。
const sensitiveKeys = ['password', 'client_secret', 'secret', 'api_key_ref']
// 页面元数据可以使用翻译 key；缺少 key 的旧标签仍原样显示，保证渐进迁移。
const { t } = useI18n()
/** 将带分区的配置标签解析为当前语言，普通业务名称不受影响。 */
function localizeLabel(label?: string): string {
  if (!label) return ''
  if (!label.includes('.')) return label
  const translated = t(label)
  if (translated !== label) return String(translated)
  // 自动推断的字段缺少字典时退回可读英文，不暴露内部 key。
  return label.startsWith('fields.') ? label.slice(7).replaceAll('_', ' ') : label
}
/** 占位符同样支持 key，并保持 undefined 交给控件使用默认行为。 */
function localizeText(text?: string): string | undefined {
  return text ? localizeLabel(text) : undefined
}

/** ID 形态的数值字段必须以字符串编辑，才能完整保留 64 位取值。 */
function isIdField(field: ResourceField) {
  return field.type === 'number' && (field.key === 'id' || field.key.endsWith('_id'))
}

/** 将不同类型的 API 值转换为可读文本，不把内容当作 HTML 执行。 */
function formatCell(value: any) {
  // null 与空值统一显示占位符，保持表格视觉一致。
  if (value === null || value === undefined || value === '') return '—'
  if (typeof value === 'boolean') return value ? t('common.yes') : t('common.no')
  if (Array.isArray(value)) return value.join(', ')
  if (typeof value === 'object') return JSON.stringify(value)
  return String(value)
}

// 将整行序列化后搜索，使演示小数据集中的嵌套对象也能被匹配。
const filteredRecords = computed(() => {
  const query = keyword.value.trim().toLowerCase()
  if (!query) return records.value
  return records.value.filter(row => JSON.stringify(row).toLowerCase().includes(query))
})
// 先筛选再分页切片，确保总条数与当前页展示结果一致。
const pagedRecords = computed(() => filteredRecords.value.slice((page.value - 1) * pageSize.value, page.value * pageSize.value))
// 优先使用显式列配置；否则从首条响应记录推断六个不含敏感信息的列。
const displayColumns = computed<ResourceColumn[]>(() => {
  // 每次语言切换都重新解析标签，保证表格标题同步更新。
  if (props.columns.length) return props.columns.map(column => ({ ...column, label: localizeLabel(column.label) }))
  const keys = Object.keys(records.value[0] || {})
    .filter(key => !['tenant_id','del_flag','create_by','update_time', ...sensitiveKeys].includes(key))
    .slice(0, 6)
  return keys.map(key => ({ prop: key, label: localizeLabel(`fields.${key}`), minWidth: 140 }))
})

/**
 * 获取数量有上限的管理数据页。演示模式最多加载 500 条并在本地筛选；
 * 大规模部署应将搜索与分页迁移到服务端执行。
 */
async function load() {
  loading.value = true
  try {
    const result = await api.get(`/api/v1/resources/${props.resource}`, { page: 1, size: 500 })
    records.value = result.records || []
  } catch (error: any) {
    ElMessage.error(error.localizedMessage || error.message)
  } finally {
    loading.value = false
  }
}

/**
 * 根据当前记录重建两种编辑器。密钥输入始终留空，并移除不可变的归属和审计字段，
 * 防止保存时意外覆盖服务端管理的数据。
 */
function resetForm(row?: any) {
  // 应用当前资源字段定义前，先清除响应式表单中的旧键。
  Object.keys(form).forEach(key => delete form[key])
  props.fields.forEach(field => {
    let value = row?.[field.key]
    // JSON 列以格式化文本编辑，提交前再解析回结构化值。
    if (field.type === 'json' && value && typeof value !== 'string') value = JSON.stringify(value, null, 2)
    if (field.type === 'password') value = ''
    if (isIdField(field) && value !== null && value !== undefined && value !== '') value = String(value)
    form[field.key] = value ?? (field.type === 'switch' ? 0 : field.type === 'number' ? undefined : '')
  })
  // 先复制记录，确保删除仅用于编辑的字段不会修改表格源数据。
  const editableJson = { ...(row || {}) }
  delete editableJson[props.idKey]
  ;['tenant_id', 'del_flag', 'create_by', 'create_time', 'update_time', ...sensitiveKeys].forEach(key => delete editableJson[key])
  jsonForm.value = JSON.stringify(editableJson, null, 2)
}
/** 根据声明的字段默认值启动一个空的新建表单。 */
function openCreate() {
  editing.value = false
  currentId.value = null
  resetForm()
  drawerVisible.value = true
}
/** 启动编辑表单，并将行 ID 留在可编辑载荷之外。 */
function openEdit(row: any) {
  editing.value = true
  currentId.value = row[props.idKey]
  const editableRow = { ...row }
  delete editableRow[props.idKey]
  resetForm(editableRow)
  drawerVisible.value = true
}

/**
 * 将当前编辑器内容规范化为 API 载荷，再创建或更新记录。
 * JSON 解析异常会被捕获并显示，避免抽屉意外关闭导致输入丢失。
 */
async function save() {
  saving.value = true
  try {
    let payload: Record<string, any>
    if (props.fields.length) {
      payload = { ...form }
      Object.entries(payload).forEach(([key, value]) => {
        // 先按字段名找到配置，再执行对应类型的转换或清理。
        const field = props.fields.find(item => item.key === key)
        // 空密码或掩码表示保持服务端已存储密钥不变，提交时删除对应字段。
        if ((field?.type === 'password' && !value) || value === '********') delete payload[key]
        // ID 不以 JavaScript Number 传输；后端会按精确字符串解析 64 位整数。
        if (isIdField(field || { key, label: '' })) {
          if (value === '' || value === null || value === undefined) delete payload[key]
          else payload[key] = String(value)
        }
        if (field?.type === 'json' && typeof value === 'string' && value.trim()) payload[key] = JSON.parse(value)
      })
    } else {
      payload = JSON.parse(jsonForm.value)
      // 更新时 URL 已标识目标行，因此删除请求体中重复的 ID 字段。
      if (editing.value) delete payload[props.idKey]
    }
    if (editing.value) await api.put(`/api/v1/resources/${props.resource}/${currentId.value}`, payload)
    else await api.post(`/api/v1/resources/${props.resource}`, payload)
    ElMessage.success(t('common.recordSaved'))
    drawerVisible.value = false
    await load()
  } catch (error: any) {
    // JSON 语法错误转换为本地化校验提示，其余 API 错误保留稳定消息。
    ElMessage.error(error instanceof SyntaxError ? t('common.invalidJson') : error.localizedMessage || error.message)
  } finally {
    saving.value = false
  }
}

/** 确认后调用 API 执行可恢复的软删除，并刷新表格。 */
async function remove(row: any) {
  try {
    await ElMessageBox.confirm(t('common.deleteConfirm'), t('common.confirmDelete'), { type: 'warning' })
    await api.del(`/api/v1/resources/${props.resource}/${row[props.idKey]}`)
    ElMessage.success(t('common.recordDeleted'))
    await load()
  } catch (error: any) {
    if (error !== 'cancel' && error?.message) ElMessage.error(error.message)
  }
}

// immediate 同时覆盖首次挂载和后续 resource 切换，修复空白首屏。
watch(() => props.resource, load, { immediate: true })
// 新搜索总是回到第一页，避免用户停留在没有结果的后续页码。
watch(keyword, () => { page.value = 1 })
// 向父页面暴露刷新方法，便于关联资源变化后同步更新表格。
defineExpose({ load })
</script>
