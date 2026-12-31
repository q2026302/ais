import { defineStore } from 'pinia'
import { ref } from 'vue'
import client from '@/api/client'

export type SearchKind = 'image' | 'message' | 'session'
export type SearchSort = 'relevance' | 'newest'
export type SearchTimeRange = 'all' | 'today' | '7d' | '30d'

export interface SearchItem {
  kind: SearchKind
  snippet?: string | null
  messageId?: number | null
  sessionId?: number | null
  sessionTitle?: string | null
  role?: 'USER' | 'ASSISTANT' | null
  messageType?: string | null
  status?: 'SUCCESS' | 'FAILED' | 'PENDING' | null
  content?: string | null
  drawPrompt?: string | null
  imageUrl?: string | null
  thumbnailUrl?: string | null
  drawSize?: string | null
  drawFormat?: string | null
  drawQuality?: string | null
  model?: string | null
  createdAt?: string | null
  favorited?: boolean | null
  favoriteId?: number | null
  title?: string | null
  updatedAt?: string | null
}

export interface SearchResponse {
  total: number
  items: SearchItem[]
}

export interface SearchParams {
  q: string
  type: SearchKind
  from?: string
  sort?: SearchSort
  favorite?: boolean
  limit?: number
  offset?: number
}

export const useSearchStore = defineStore('search', () => {
  const isOpen = ref(false)
  const query = ref('')

  function open(initialQuery?: string) {
    if (initialQuery !== undefined) query.value = initialQuery
    isOpen.value = true
  }

  function close() {
    isOpen.value = false
  }

  function search(params: SearchParams, signal?: AbortSignal): Promise<SearchResponse> {
    const queryParams: Record<string, string | number | boolean> = {
      q: params.q,
      type: params.type,
    }
    if (params.from) queryParams.from = params.from
    if (params.sort) queryParams.sort = params.sort
    if (params.favorite !== undefined) queryParams.favorite = params.favorite
    if (params.limit !== undefined) queryParams.limit = params.limit
    if (params.offset !== undefined) queryParams.offset = params.offset

    return client.get<SearchResponse>('/api/search', {
      params: queryParams,
      signal,
    }).then((response) => response.data)
  }

  return {
    isOpen,
    query,
    open,
    close,
    search,
  }
})
