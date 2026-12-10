import { useLayoutEffect, useRef } from 'react'

const layers: Array<() => void> = []

export const hasBackLayer = () => layers.length > 0

export const dismissBackLayer = () => {
  const dismiss = layers.at(-1)
  dismiss?.()
  return Boolean(dismiss)
}

/** Android 系统返回只交给当前最上层的浮层。 */
export const useBackLayer = (open: boolean, onBack: () => void) => {
  const onBackRef = useRef(onBack)
  onBackRef.current = onBack
  useLayoutEffect(() => {
    if (!open) {
      return
    }
    const dismiss = () => onBackRef.current()
    layers.push(dismiss)
    return () => {
      layers.splice(layers.indexOf(dismiss), 1)
    }
  }, [open])
}
