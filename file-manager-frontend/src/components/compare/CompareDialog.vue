<template>
  <el-dialog
    v-model="visible"
    title="文件比较"
    width="94%"
    top="4vh"
    class="cmp-dialog"
    destroy-on-close
    @closed="handleClosed"
  >
    <div class="cmp-body">
      <!-- 目录选择 -->
      <div class="pick-row">
        <div class="pick-card">
          <div class="pick-title">
            左侧目录
            <span class="pick-tag">源</span>
          </div>
          <el-select
            v-model="left.serverId"
            placeholder="选择服务器"
            class="server-select"
            @change="handleServerChange('left')"
          >
            <el-option v-for="s in serverStore.servers" :key="s.id" :label="s.name" :value="s.id" />
          </el-select>
          <div class="path-line">
            <el-input v-model="left.path" placeholder="/" clearable />
            <el-button @click="openPicker('left')">浏览</el-button>
          </div>
        </div>

        <div class="pick-arrow">→</div>

        <div class="pick-card">
          <div class="pick-title">右侧目录<span class="pick-tag">在其全目录里找相同内容</span></div>
          <el-select
            v-model="right.serverId"
            placeholder="选择服务器"
            class="server-select"
            @change="handleServerChange('right')"
          >
            <el-option v-for="s in serverStore.servers" :key="s.id" :label="s.name" :value="s.id" />
          </el-select>
          <div class="path-line">
            <el-input v-model="right.path" placeholder="/" clearable />
            <el-button @click="openPicker('right')">浏览</el-button>
          </div>
        </div>
      </div>

      <!-- 选项 -->
      <div class="option-row">
        <span class="opt-label">最小文件</span>
        <el-input-number
          v-model="minSizeMb"
          :min="0"
          :max="102400"
          :step="1"
          size="small"
          controls-position="right"
          class="num-input"
        />
        <span class="opt-unit">MB</span>
        <el-checkbox v-model="ignoreHidden">忽略隐藏/系统文件</el-checkbox>
        <el-tooltip content="默认按「大小 + 头尾各 4MB」判断；勾选后读完整内容算哈希，最准但最慢" placement="top">
          <el-checkbox v-model="strict">严格模式</el-checkbox>
        </el-tooltip>

        <div class="opt-right">
          <el-button v-if="running" @click="cancel">取消比较</el-button>
          <el-tooltip :disabled="!sameTarget" content="左右两侧是同一个目录" placement="top">
            <span>
              <el-button
                type="primary"
                :loading="starting"
                :disabled="running || sameTarget || !left.path || !right.path"
                @click="start"
              >
                开始比较
              </el-button>
            </span>
          </el-tooltip>
        </div>
      </div>

      <div v-if="sameTarget" class="pick-warning">
        左右两侧是同一台服务器的同一个目录（路径不区分大小写），请换一个目录。
      </div>

      <!-- 进度 -->
      <div v-if="task" class="progress-box">
        <el-progress :percentage="task.percent || 0" :status="progressStatus" :stroke-width="10" />
        <div class="progress-meta">
          <span class="phase">{{ phaseText }}</span>
          <span>左 {{ task.scannedLeft }} · 右 {{ task.scannedRight }} 个文件</span>
          <span v-if="task.hashTotal">已比对内容 {{ task.hashedCount }}/{{ task.hashTotal }}</span>
          <span v-if="task.warningCount" class="warn">跳过 {{ task.warningCount }} 个读取失败的文件</span>
          <span v-if="task.status === 'FAILED'" class="error">{{ task.message }}</span>
          <span v-else-if="task.message && task.status !== 'RUNNING'" class="msg">{{ task.message }}</span>
        </div>
        <div class="progress-tip">{{ leftLabel }} → {{ rightLabel }}</div>
      </div>

      <!-- 结果 -->
      <template v-if="task && task.status === 'DONE' && task.summary">
        <div class="summary">
          <div class="sum-item highlight">
            <b>{{ task.summary.diffCount }}</b><span>未找到</span>
          </div>
          <div class="sum-item">
            <b>{{ task.summary.sizeMissCount }}</b><span>无同大小</span>
          </div>
          <div class="sum-item">
            <b>{{ task.summary.contentMissCount }}</b><span>内容不同</span>
          </div>
          <div class="sum-item">
            <b>{{ task.summary.identicalCount }}</b><span>已找到</span>
          </div>
          <div class="sum-actions">
            <el-button size="small" :disabled="!entryTotal" @click="exportCsv">导出报告 CSV</el-button>
          </div>
        </div>

        <div class="filter-row">
          <el-radio-group v-model="filters.type" size="small" @change="applyFilters">
            <el-radio-button value="all">全部</el-radio-button>
            <el-radio-button value="SIZE_MISS">无同大小</el-radio-button>
            <el-radio-button value="CONTENT_MISS">内容不同</el-radio-button>
          </el-radio-group>
          <span class="opt-label">最小</span>
          <el-input-number
            v-model="filters.minSizeMb"
            :min="0"
            size="small"
            controls-position="right"
            class="num-input"
            @change="applyFilters"
          />
          <span class="opt-unit">MB</span>
          <span class="filter-count">共 {{ entryTotal }} 项</span>
        </div>

        <div class="result-hint">
          按<strong>内容</strong>匹配，不看路径：只要右侧任意位置存在相同内容的文件，就算已上传。
          <template v-if="task.summary.rightUnmatchedCount">
            右侧另有 {{ task.summary.rightUnmatchedCount }} 个文件在左侧找不到，不影响结论。
          </template>
          <template v-if="task.summary.rightUnknownSizeCount">
            右侧有 {{ task.summary.rightUnknownSizeCount }} 个文件未返回大小，已改为按内容比对。
          </template>
          <template v-if="task.summary.leftUnknownSizeCount">
            左侧有 {{ task.summary.leftUnknownSizeCount }} 个文件未返回大小，已改为按内容比对。
          </template>
          <template v-if="task.summary.entryCount < task.summary.diffCount">
            同内容的多份副本已合并：{{ task.summary.diffCount }} 个文件显示为 {{ task.summary.entryCount }} 条记录（悬停「副本」可看全部路径）。
          </template>
          <template v-if="!strict">当前按「大小 + 头尾采样」判断。</template>
        </div>

        <el-empty
          v-if="!entryTotal"
          description="左侧文件在右侧都能找到相同内容"
        />

        <template v-else>
          <el-table :data="entries" size="small" border class="cmp-table" height="44vh">
            <el-table-column label="类型" width="150">
              <template #default="{ row }">
                <el-tag size="small" :type="tagType(row.type)" effect="plain">
                  {{ typeLabel(row.type) }}
                </el-tag>
              </template>
            </el-table-column>
            <el-table-column prop="relativePath" label="相对路径" min-width="180" show-overflow-tooltip />
            <el-table-column label="副本" width="76" align="center">
              <template #default="{ row }">
                <el-tooltip v-if="row.duplicateCount > 1" placement="top">
                  <template #content>
                    <div v-for="p in row.duplicatePaths" :key="p" class="dup-path">{{ p }}</div>
                  </template>
                  <span class="dup-count">×{{ row.duplicateCount }}</span>
                </el-tooltip>
                <span v-else class="dup-count muted">1</span>
              </template>
            </el-table-column>
            <el-table-column label="左侧完整路径" min-width="260" show-overflow-tooltip>
              <template #default="{ row }">{{ row.leftPath }}</template>
            </el-table-column>
            <el-table-column label="大小" width="100">
              <template #default="{ row }">{{ formatFileSize(row.leftSize) }}</template>
            </el-table-column>
            <el-table-column label="修改时间" width="160">
              <template #default="{ row }">{{ row.leftModified || '—' }}</template>
            </el-table-column>
            <el-table-column prop="rightHint" label="说明" min-width="220" show-overflow-tooltip />
            <el-table-column label="操作" width="90" fixed="right">
              <template #default="{ row }">
                <el-button link size="small" @click="copyPaths(row)">复制路径</el-button>
              </template>
            </el-table-column>
          </el-table>

          <el-pagination
            v-if="entryTotal > pageSize"
            class="pager"
            layout="total, prev, pager, next"
            :total="entryTotal"
            :page-size="pageSize"
            :current-page="page + 1"
            @current-change="handlePageChange"
          />
        </template>
      </template>
    </div>
  </el-dialog>

  <!-- 目录选择 -->
  <el-dialog v-model="pickerVisible" title="选择目录" width="460px" append-to-body class="cmp-picker">
    <div class="picker-server">{{ pickerServerName }}</div>
    <el-tree
      ref="pickerTreeRef"
      :key="pickerKey"
      lazy
      :load="loadPickerNode"
      :props="treeProps"
      node-key="path"
      highlight-current
      class="picker-tree"
      @node-click="onPickerNodeClick"
    />
    <template #footer>
      <div class="picker-footer">
        <span class="picker-hint">{{ pickerTarget?.path || '/' }}</span>
        <div>
          <el-button @click="pickerVisible = false">取消</el-button>
          <el-button type="primary" @click="confirmPicker">选择此目录</el-button>
        </div>
      </div>
    </template>
  </el-dialog>
</template>

<script setup>
import { ref, reactive, computed } from 'vue'
import { ElMessage } from 'element-plus'
import { useServerStore } from '@/store/server'
import { getDirectoryTree } from '@/api/file'
import {
  startCompare,
  getCompareTask,
  getCompareEntries,
  cancelCompare,
  exportCompareCsv
} from '@/api/compare'
import { formatFileSize } from '@/utils/file-type'

const serverStore = useServerStore()

const visible = ref(false)
const left = reactive({ serverId: null, path: '/' })
const right = reactive({ serverId: null, path: '/' })
const minSizeMb = ref(0)
const ignoreHidden = ref(true)
const strict = ref(false)

const starting = ref(false)
const task = ref(null)
const leftLabel = ref('')
const rightLabel = ref('')

const entries = ref([])
const entryTotal = ref(0)
const page = ref(0)
const pageSize = 20
const filters = reactive({ type: 'all', minSizeMb: 0 })

let timer = null

const running = computed(() => task.value?.status === 'RUNNING')
const progressStatus = computed(() => {
  const s = task.value?.status
  if (s === 'DONE') return 'success'
  if (s === 'FAILED') return 'exception'
  if (s === 'CANCELLED') return 'warning'
  return ''
})

const phaseText = computed(() => {
  switch (task.value?.phase) {
    case 'SCAN_LEFT': return '正在扫描左侧目录…'
    case 'SCAN_RIGHT': return '正在扫描右侧目录…'
    case 'HASHING': return '正在比对内容（只读）…'
    case 'COMPARING': return '正在整理差异…'
    case 'DONE': return '比较完成'
    default: return ''
  }
})

function typeLabel(type) {
  if (type === 'SIZE_MISS') return '未找到（无同大小）'
  if (type === 'CONTENT_MISS') return '未找到（内容不同）'
  return type
}

function tagType(type) {
  if (type === 'SIZE_MISS') return 'danger'
  if (type === 'CONTENT_MISS') return 'warning'
  return 'info'
}

/* ---------------- 打开 / 关闭 ---------------- */

function open(options = {}) {
  const server = serverStore.currentServer
  const serverId = options.serverId ?? server?.id ?? null
  left.serverId = serverId
  right.serverId = serverId
  left.path = options.path || '/'
  right.path = (options.path || '/') === '/' ? '' : '/'
  filters.type = 'all'
  filters.minSizeMb = 0
  resetResult()
  visible.value = true
}

function resetResult() {
  stopTimer()
  task.value = null
  entries.value = []
  entryTotal.value = 0
  page.value = 0
}

function handleClosed() {
  stopTimer()
  if (task.value?.status === 'RUNNING' && task.value?.id) {
    cancelCompare(task.value.id).catch(() => {})
  }
}

/* ---------------- 启动与轮询 ---------------- */

async function start() {
  if (left.serverId == null || right.serverId == null) {
    ElMessage.warning('请先选择服务器')
    return
  }
  if (!String(left.path || '').trim() || !String(right.path || '').trim()) {
    ElMessage.warning('请填写目录路径')
    return
  }

  starting.value = true
  resetResult()
  try {
    const res = await startCompare({
      leftServerId: left.serverId,
      rightServerId: right.serverId,
      leftPath: left.path.trim(),
      rightPath: right.path.trim(),
      minSize: Math.max(0, Math.round(minSizeMb.value * 1024 * 1024)),
      ignoreHidden: ignoreHidden.value,
      strict: strict.value
    })
    task.value = {
      id: res.taskId,
      status: 'RUNNING',
      phase: 'SCAN_LEFT',
      percent: 0,
      scannedLeft: 0,
      scannedRight: 0,
      hashTotal: 0,
      hashedCount: 0,
      warningCount: 0
    }
    leftLabel.value = `${serverName(left.serverId)} · ${left.path.trim()}`
    rightLabel.value = `${serverName(right.serverId)} · ${right.path.trim()}`
    poll()
  } catch (e) {
    // 全局拦截器已提示
  } finally {
    starting.value = false
  }
}

function serverName(id) {
  return serverStore.servers.find((s) => s.id === id)?.name || '服务器'
}

function poll() {
  stopTimer()
  timer = setInterval(async () => {
    if (!task.value?.id) return
    try {
      const t = await getCompareTask(task.value.id)
      task.value = t
      if (t.status !== 'RUNNING') {
        stopTimer()
        if (t.status === 'DONE') {
          page.value = 0
          loadEntries()
        }
      }
    } catch (e) {
      stopTimer()
    }
  }, 1000)
}

function stopTimer() {
  if (timer) {
    clearInterval(timer)
    timer = null
  }
}

async function cancel() {
  if (!task.value?.id) return
  try {
    await cancelCompare(task.value.id)
  } catch (e) {
    // 已提示
  }
}

/* ---------------- 结果 ---------------- */

async function loadEntries() {
  if (!task.value?.id) return
  try {
    const res = await getCompareEntries(task.value.id, {
      page: page.value,
      size: pageSize,
      type: filters.type === 'all' ? undefined : filters.type,
      minSize: filters.minSizeMb > 0 ? Math.round(filters.minSizeMb * 1024 * 1024) : undefined
    })
    entries.value = res.items || []
    entryTotal.value = res.total || 0
  } catch (e) {
    entries.value = []
    entryTotal.value = 0
  }
}

function applyFilters() {
  page.value = 0
  loadEntries()
}

function handlePageChange(p) {
  page.value = p - 1
  loadEntries()
}

async function copyPaths(row) {
  const text = row.leftPath
  try {
    await navigator.clipboard.writeText(text)
    ElMessage.success('已复制路径')
  } catch (e) {
    const ta = document.createElement('textarea')
    ta.value = text
    document.body.appendChild(ta)
    ta.select()
    document.execCommand('copy')
    document.body.removeChild(ta)
    ElMessage.success('已复制路径')
  }
}

async function exportCsv() {
  try {
    const res = await exportCompareCsv(task.value.id)
    const url = URL.createObjectURL(res.data)
    const a = document.createElement('a')
    a.href = url
    a.download = `compare-${task.value.id}.csv`
    document.body.appendChild(a)
    a.click()
    document.body.removeChild(a)
    URL.revokeObjectURL(url)
  } catch (e) {
    ElMessage.error('导出失败')
  }
}

/* ---------------- 目录选择 ---------------- */

const pickerVisible = ref(false)
const pickerSide = ref('left')
const pickerTarget = ref(null)
const pickerTreeRef = ref(null)
const pickerKey = ref(0)
const treeProps = { label: 'name', isLeaf: () => false }

const pickerServerName = computed(() => {
  const id = pickerSide.value === 'left' ? left.serverId : right.serverId
  return serverName(id)
})

function openPicker(side) {
  const serverId = side === 'left' ? left.serverId : right.serverId
  if (serverId == null) {
    ElMessage.warning('请先选择服务器')
    return
  }
  pickerSide.value = side
  pickerTarget.value = { path: '/' }
  // 每次打开都重建目录树, 避免看到上一次(甚至另一台服务器)的缓存节点
  pickerKey.value++
  pickerVisible.value = true
}

async function loadPickerNode(node, resolve) {
  const serverId = pickerSide.value === 'left' ? left.serverId : right.serverId
  const path = node.level === 0 ? '/' : node.data.path
  try {
    const list = await getDirectoryTree(serverId, path, 1, 500, false, 0)
    resolve(
      (list || [])
        .filter((e) => e.isDirectory)
        .map((e) => ({ name: e.name, path: e.path }))
    )
  } catch (e) {
    resolve([])
  }
}

function onPickerNodeClick(data) {
  pickerTarget.value = data
}

function confirmPicker() {
  const target = pickerSide.value === 'left' ? left : right
  target.path = pickerTarget.value?.path || '/'
  pickerVisible.value = false
}

/** 切换服务器: 目录属于旧服务器, 必须重置, 同时清掉旧结果 */
function handleServerChange(side) {
  if (task.value?.status === 'RUNNING' && task.value?.id) {
    cancelCompare(task.value.id).catch(() => {})
  }
  const target = side === 'left' ? left : right
  target.path = '/'
  resetResult()
  pickerKey.value++
  if (pickerVisible.value && pickerSide.value === side) {
    pickerVisible.value = false
  }
}

/* ---------------- 同一目录校验 ---------------- */

function normalizePath(path) {
  if (path == null) return ''
  let s = String(path).trim().replace(/\\/g, '/')
  if (!s) return ''
  if (!s.startsWith('/')) s = '/' + s
  s = s.replace(/\/{2,}/g, '/')
  while (s.length > 1 && s.endsWith('/')) s = s.slice(0, -1)
  return s
}

const sameTarget = computed(() => {
  const l = normalizePath(left.path)
  const r = normalizePath(right.path)
  if (!l || !r) return false
  if (left.serverId == null || left.serverId !== right.serverId) return false
  return l.toLowerCase() === r.toLowerCase()
})

defineExpose({ open })
</script>

<style scoped>
.cmp-body {
  display: flex;
  flex-direction: column;
  gap: 14px;
  min-height: 200px;
}

.pick-row {
  display: flex;
  align-items: stretch;
  gap: 12px;
}

.pick-card {
  flex: 1;
  min-width: 0;
  padding: 12px;
  border: 1px solid var(--border-color);
  border-radius: var(--radius-control);
  background: var(--bg-secondary);
}

.pick-title {
  display: flex;
  align-items: center;
  gap: 6px;
  margin-bottom: 8px;
  font-size: 13px;
  color: var(--text-secondary);
}

.pick-tag {
  padding: 0 6px;
  font-size: 11px;
  line-height: 16px;
  border-radius: 4px;
  color: var(--text-muted);
  border: 1px solid var(--border-color);
}

.server-select {
  width: 100%;
  margin-bottom: 8px;
}

.path-line {
  display: flex;
  gap: 8px;
}

.path-line .el-input {
  flex: 1;
}

.pick-arrow {
  display: flex;
  align-items: center;
  color: var(--text-muted);
  font-size: 18px;
}

.pick-warning {
  padding: 8px 12px;
  font-size: 12px;
  color: #e6a23c;
  border: 1px solid rgba(230, 162, 60, 0.35);
  border-radius: var(--radius-control);
  background: rgba(230, 162, 60, 0.08);
}

.option-row {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}

.opt-label {
  font-size: 12px;
  color: var(--text-muted);
}

.opt-unit {
  font-size: 12px;
  color: var(--text-muted);
  margin-left: -4px;
}

.num-input {
  width: 108px;
}

.opt-right {
  margin-left: auto;
  display: flex;
  gap: 8px;
}

.progress-box {
  padding: 12px 14px;
  border: 1px solid var(--border-color);
  border-radius: var(--radius-control);
  background: var(--bg-secondary);
}

.progress-meta {
  display: flex;
  flex-wrap: wrap;
  gap: 14px;
  margin-top: 8px;
  font-size: 12px;
  color: var(--text-muted);
}

.progress-meta .phase {
  color: var(--text-primary);
}

.progress-meta .warn {
  color: #e6a23c;
}

.progress-meta .error {
  color: #f56c6c;
}

.progress-tip {
  margin-top: 6px;
  font-size: 12px;
  color: var(--text-muted);
  word-break: break-all;
}

.summary {
  display: flex;
  align-items: center;
  gap: 28px;
  padding: 12px 14px;
  border: 1px solid var(--border-color);
  border-radius: var(--radius-control);
  background: var(--bg-secondary);
}

.sum-item {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.sum-item b {
  font-size: 20px;
  font-weight: 600;
  color: var(--text-primary);
}

.sum-item span {
  font-size: 12px;
  color: var(--text-muted);
}

.sum-item.highlight b {
  color: #f56c6c;
}

.sum-actions {
  margin-left: auto;
}

.filter-row {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}

.filter-count {
  margin-left: auto;
  font-size: 12px;
  color: var(--text-muted);
}

.result-hint {
  padding: 8px 12px;
  font-size: 12px;
  color: var(--text-secondary);
  border: 1px dashed var(--border-color);
  border-radius: var(--radius-control);
  background: var(--bg-secondary);
}

.cmp-table :deep(.cell) {
  font-size: 12px;
}

.dup-count {
  cursor: default;
  color: #e6a23c;
  font-weight: 600;
}

.dup-count.muted {
  color: var(--text-muted);
  font-weight: 400;
}

.dup-path {
  font-size: 12px;
  line-height: 1.6;
  word-break: break-all;
}

.missing {
  color: #f56c6c;
}

.pager {
  justify-content: center;
}

.picker-server {
  margin-bottom: 8px;
  font-size: 12px;
  color: var(--text-muted);
}

.picker-tree {
  max-height: 46vh;
  overflow: auto;
}

.picker-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}

.picker-hint {
  font-size: 12px;
  color: var(--text-muted);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
</style>
