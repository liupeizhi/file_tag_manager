import axios from 'axios'
import request from './request'

/** 发起一次单向比较; 返回 { taskId } */
export function startCompare(data) {
  return request.post('/compare', data)
}

/** 查询任务状态与进度 */
export function getCompareTask(taskId) {
  return request.get(`/compare/tasks/${taskId}`)
}

/** 分页取差异列表 */
export function getCompareEntries(taskId, params) {
  return request.get(`/compare/tasks/${taskId}/entries`, { params })
}

export function cancelCompare(taskId) {
  return request.post(`/compare/tasks/${taskId}/cancel`)
}

/**
 * 导出 CSV。
 * 走原始 axios: 全局拦截器会把 blob 当成业务响应解析。
 */
export function exportCompareCsv(taskId) {
  return axios.get(`/api/compare/tasks/${taskId}/export`, { responseType: 'blob' })
}
