<template>
  <el-dialog
    :model-value="modelValue"
    title="设置标签"
    width="500px"
    append-to-body
    :z-index="3000"
    class="file-tag-dialog"
    @update:model-value="$emit('update:modelValue', $event)"
  >
    <div class="tag-dialog-content" v-loading="loading">
      <div class="current-file">文件：{{ file?.name }}</div>

      <el-tabs v-if="!loading && groups.length" v-model="activeGroup" type="card" class="tag-dialog-tabs">
        <el-tab-pane
          v-for="group in groups"
          :key="group.id"
          :label="group.name"
          :name="String(group.id)"
        >
          <el-tree
            :ref="(el) => (treeRefs[group.id] = el)"
            :data="group.tags"
            :props="{ label: 'name', children: 'children' }"
            node-key="id"
            show-checkbox
            check-strictly
            default-expand-all
            :default-checked-keys="checkedKeysFor(group.id)"
            class="tag-tree"
          >
            <template #default="{ data }">
              <span class="tag-tree-node">
                <span class="tag-color-dot" :style="{ backgroundColor: data.color }"></span>
                <span>{{ data.name }}</span>
              </span>
            </template>
          </el-tree>
          <el-empty
            v-if="!group.tags || group.tags.length === 0"
            description="暂无标签"
            :image-size="60"
          />
        </el-tab-pane>
      </el-tabs>
      <el-empty v-else-if="!loading" description="还没有标签，先去标签页创建一个吧" :image-size="70" />
    </div>

    <template #footer>
      <el-button @click="$emit('update:modelValue', false)">取消</el-button>
      <el-button type="primary" :loading="saving" :disabled="!file" @click="save">保存</el-button>
    </template>
  </el-dialog>
</template>

<script setup>
import { ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { getTagGroups, getFileTags, setFileTags } from '@/api/tag'

const props = defineProps({
  modelValue: Boolean,
  file: Object,
  serverId: Number
})

const emit = defineEmits(['update:modelValue', 'saved'])

const groups = ref([])
const checkedIds = ref([])
const activeGroup = ref('')
const treeRefs = {}
const loading = ref(false)
const saving = ref(false)

/** 递归收集一个分组下所有标签 id（用于把已选标签分配到对应的树） */
function collectIds(tags, out = []) {
  for (const tag of tags || []) {
    out.push(tag.id)
    collectIds(tag.children, out)
  }
  return out
}

function checkedKeysFor(groupId) {
  const group = groups.value.find((g) => g.id === groupId)
  if (!group) return []
  const ids = new Set(collectIds(group.tags))
  return checkedIds.value.filter((id) => ids.has(id))
}

async function load() {
  if (!props.file?.path || props.serverId == null) return
  loading.value = true
  try {
    const [groupList, fileTags] = await Promise.all([
      getTagGroups(),
      getFileTags(props.file.path, props.serverId).catch(() => [])
    ])
    groups.value = groupList || []
    checkedIds.value = (fileTags || []).map((t) => t.id)

    // 打开时定位到包含已选标签的分组，否则停在第一个
    const withChecked = groups.value.find((g) => checkedKeysFor(g.id).length > 0)
    activeGroup.value = String((withChecked || groups.value[0])?.id ?? '')
  } finally {
    loading.value = false
  }
}

async function save() {
  if (!props.file?.path || props.serverId == null) return
  saving.value = true
  try {
    const ids = []
    for (const group of groups.value) {
      const tree = treeRefs[group.id]
      if (tree) ids.push(...(tree.getCheckedKeys(false) || []))
    }
    await setFileTags(props.file.path, props.serverId, ids)
    ElMessage.success('标签已保存')
    emit('saved', ids)
    emit('update:modelValue', false)
  } catch (e) {
    ElMessage.error('保存标签失败')
  } finally {
    saving.value = false
  }
}

watch(
  () => props.modelValue,
  (val) => {
    if (val) {
      // 每次打开都重新拉一次，避免看到旧的标签树
      Object.keys(treeRefs).forEach((k) => delete treeRefs[k])
      load()
    }
  }
)
</script>

<style scoped>
.tag-dialog-content {
  max-height: 500px;
  overflow-y: auto;
}

.current-file {
  padding: 8px 0;
  margin-bottom: 12px;
  color: var(--text-secondary);
  font-size: 13px;
  border-bottom: 1px solid var(--border-color);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.tag-dialog-tabs {
  min-height: 300px;
}

.tag-dialog-tabs :deep(.el-tabs__header) {
  margin-bottom: 12px;
}

.tag-dialog-tabs :deep(.el-tabs__content) {
  overflow-y: auto;
  max-height: 350px;
}

.tag-tree {
  margin-top: 8px;
}

.tag-tree-node {
  display: flex;
  align-items: center;
}

.tag-color-dot {
  display: inline-block;
  width: 12px;
  height: 12px;
  border-radius: 2px;
  margin-right: 8px;
  flex-shrink: 0;
}
</style>
