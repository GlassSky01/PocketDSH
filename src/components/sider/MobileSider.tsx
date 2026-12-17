import { useEffect, useLayoutEffect, useRef } from 'react'
import { hasBackLayer } from '../base/backLayer.js'
import { useSearchPanel } from '../search/searchPanelState.js'
import { closeMobileSider, openMobileSider, useMobileSider } from './mobileSiderState.js'
import { Sider } from './Sider.js'
import styles from './Sider.module.css'

const swipeSlop = 10
const swipeCommit = 64
const flickMinimum = 20
const flickSpeed = 0.5 // CSS pixels per millisecond
const sampleWindow = 100
const swipeExcluded = 'input, textarea, select, [contenteditable], pre, table'

export const MobileSider = () => {
  const open = useMobileSider((state) => state.open)
  const layerRef = useRef<HTMLDivElement>(null)
  const drawerRef = useRef<HTMLDivElement>(null)

  useLayoutEffect(() => {
    if (drawerRef.current) {
      drawerRef.current.inert = !open
    }
  }, [open])

  useEffect(() => {
    const layer = layerRef.current
    const drawer = drawerRef.current
    const frame = layer?.parentElement
    if (!layer || !drawer || !frame) {
      return
    }

    let swipe: { id: number; x: number; y: number; width: number; dragging: boolean; samples: { x: number; time: number }[] } | undefined
    const reset = () => {
      swipe = undefined
      delete layer.dataset.dragging
      layer.style.removeProperty('--drawer-progress')
    }
    const start = (event: TouchEvent) => {
      reset()
      const target = event.target
      if (
        event.touches.length !== 1 ||
        !(target instanceof Element) ||
        !frame.contains(target) ||
        target.closest(swipeExcluded) ||
        hasBackLayer() ||
        (!open && useSearchPanel.getState().entry !== null)
      ) {
        return
      }
      const touch = event.touches[0]
      if (open && !layer.contains(target)) {
        return
      }
      swipe = {
        id: touch.identifier,
        x: touch.clientX,
        y: touch.clientY,
        width: drawer.offsetWidth,
        dragging: false,
        samples: [{ x: touch.clientX, time: event.timeStamp }],
      }
    }
    const move = (event: TouchEvent) => {
      if (!swipe || event.touches.length !== 1) {
        reset()
        return
      }
      const touch = event.touches[0]
      const dx = touch.clientX - swipe.x
      const dy = touch.clientY - swipe.y
      if (!swipe.dragging) {
        if (Math.max(Math.abs(dx), Math.abs(dy)) < swipeSlop) {
          return
        }
        if (Math.abs(dx) <= Math.abs(dy) * 1.25 || (open ? dx >= 0 : dx <= 0) || !event.cancelable) {
          reset()
          return
        }
        swipe.dragging = true
        layer.dataset.dragging = ''
      }
      swipe.samples.push({ x: touch.clientX, time: event.timeStamp })
      while (swipe.samples.length > 1 && event.timeStamp - swipe.samples[0].time > sampleWindow) {
        swipe.samples.shift()
      }
      event.preventDefault()
      const progress = (open ? 1 : 0) + dx / swipe.width
      layer.style.setProperty('--drawer-progress', String(Math.min(1, Math.max(0, progress))))
    }
    const end = (event: TouchEvent) => {
      if (swipe?.dragging) {
        const touch = Array.from(event.changedTouches).find(({ identifier }) => identifier === swipe?.id)
        const direction = open ? -1 : 1
        const distance = touch ? (touch.clientX - swipe.x) * direction : 0
        const sample = swipe.samples[0]
        const elapsed = event.timeStamp - sample.time
        const flick = touch && distance >= flickMinimum && elapsed > 0 && elapsed <= sampleWindow &&
          (touch.clientX - sample.x) * direction / elapsed >= flickSpeed
        if (distance >= swipeCommit || flick) {
          if (open) {
            closeMobileSider()
          } else {
            openMobileSider()
          }
          // 由开合状态更新后的 effect 清理拖动进度。
          return
        }
      }
      reset()
    }

    frame.addEventListener('touchstart', start, { passive: true })
    frame.addEventListener('touchmove', move, { passive: false })
    frame.addEventListener('touchend', end)
    frame.addEventListener('touchcancel', reset)
    return () => {
      reset()
      frame.removeEventListener('touchstart', start)
      frame.removeEventListener('touchmove', move)
      frame.removeEventListener('touchend', end)
      frame.removeEventListener('touchcancel', reset)
    }
  }, [open])

  return (
    <div ref={layerRef} className={styles.drawerLayer} data-open={open}>
      <div className={styles.drawerMask} onClick={closeMobileSider} />
      <div ref={drawerRef} className={styles.drawer} aria-hidden={!open}>
        <Sider mobile />
      </div>
    </div>
  )
}
