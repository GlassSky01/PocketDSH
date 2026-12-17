import clsx from 'clsx'
import { Fragment, useLayoutEffect, useState, type ReactNode } from 'react'
import { createPortal } from 'react-dom'
import { useAnchoredPosition, useDismiss, type Side } from './anchored.js'
import { IconCheckOutline16 } from './icons.js'
import styles from './Menu.module.css'

export type MenuOption = {
  key: string
  label: string
  icon: ReactNode
  danger?: boolean
  separatorBefore?: boolean
  disabledReason?: string
  selected?: boolean
  onSelect?: () => void
}

/** 点击触发，向下展开；点外部或 Esc 关闭 */
export const Menu = ({
  options,
  children,
  variant,
  fullHeight,
  centered,
  side,
}: {
  options: MenuOption[]
  children: (props: { open: boolean; toggle: () => void }) => ReactNode
  variant?: 'workspace'
  fullHeight?: boolean
  centered?: boolean
  side?: Side
}) => {
  const [open, setOpen] = useState(false)
  const close = () => setOpen(false)
  // 左侧对齐并再左移 5px，让菜单文字与触发元素图标对齐
  const { anchorRef, floatingRef, position } = useAnchoredPosition<HTMLSpanElement, HTMLDivElement>(
    open,
    { side, align: centered ? 'center' : 'start', alignOffset: centered ? 0 : -5, offset: 4, maxHeight: fullHeight ? undefined : 400 }
  )
  useDismiss(open, [anchorRef, floatingRef], close)
  useLayoutEffect(() => {
    if (open) {
      floatingRef.current
        ?.querySelector<HTMLButtonElement>('button:not([aria-disabled="true"])')
        ?.focus()
    }
  }, [open, floatingRef])

  return (
    <>
      <span ref={anchorRef} className={styles.anchor}>
        {children({ open, toggle: () => setOpen((value) => !value) })}
      </span>
      {open
        ? createPortal(
            <div
              ref={floatingRef}
              className={clsx(styles.menu, fullHeight && styles.fullMenu, variant === 'workspace' && styles.workspaceMenu)}
              style={position ?? undefined}
              role="menu"
              onKeyDown={(event) => {
                if (event.key === 'Escape') {
                  anchorRef.current?.querySelector('button')?.focus()
                }
                if (event.key === 'ArrowDown' || event.key === 'ArrowUp') {
                  const items = Array.from(
                    event.currentTarget.querySelectorAll<HTMLButtonElement>(
                      'button:not([aria-disabled="true"])'
                    )
                  )
                  const index = items.findIndex((item) => item === document.activeElement)
                  const direction = event.key === 'ArrowDown' ? 1 : -1
                  event.preventDefault()
                  items[(index + direction + items.length) % items.length]?.focus()
                }
              }}
            >
              {options.map((option) => (
                <Fragment key={option.key}>
                  {option.separatorBefore ? (
                    <div className={styles.separator} role="separator" />
                  ) : null}
                  <button
                    type="button"
                    role={option.selected === undefined ? 'menuitem' : 'menuitemradio'}
                    aria-checked={option.selected}
                    aria-disabled={Boolean(option.disabledReason) || undefined}
                    aria-description={option.disabledReason}
                    tabIndex={option.disabledReason ? -1 : undefined}
                    title={option.disabledReason}
                    className={clsx(styles.option, option.danger && styles.danger)}
                    onClick={() => {
                      if (!option.disabledReason) {
                        setOpen(false)
                        option.onSelect?.()
                      }
                    }}
                  >
                    {option.icon && <span className={styles.icon}>{option.icon}</span>}
                    <span className={styles.label}>{option.label}</span>
                    {option.selected ? <IconCheckOutline16 /> : null}
                  </button>
                </Fragment>
              ))}
            </div>,
            document.body
          )
        : null}
    </>
  )
}
