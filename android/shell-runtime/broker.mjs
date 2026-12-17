// Coalesce independent reads from isomorphic-git's parallel walks. Keep mutation
// planning and byte-carrying requests separate. Never queue unbounded WebView IPC.
export function fileBroker(send) {
  const backlog = []
  const active = new Map()
  let sequence = 0
  let scheduled = false

  function pump() {
    scheduled = false
    while (backlog.length && active.size < 8) {
      const first = backlog.shift()
      const batch = [first]
      if (first.op === 'gitHash' || first.op === 'list' || first.op === 'read' || first.op === 'readOptional') {
        const limit = first.op === 'list' ? 16 : first.op.startsWith('read') ? 8 : 64
        while (batch.length < limit && backlog[0]?.op === first.op) {
          batch.push(backlog.shift())
        }
      }
      const id = ++sequence
      active.set(id, batch)
      if (batch.length === 1) {
        send({ id, op: first.op, path: first.path })
      } else {
        send({ id, op: first.op + 'Batch', path: JSON.stringify(batch.map(item => item.path)) })
      }
    }
  }

  function schedule() {
    if (!scheduled && active.size < 8) {
      scheduled = true
      queueMicrotask(pump)
    }
  }

  function request(op, path) {
    return new Promise((resolve, reject) => {
      if (backlog.length >= 16384) {
        reject(Error('Too many queued file requests'))
        return
      }
      backlog.push({ op, path, resolve, reject })
      schedule()
    })
  }
  request.gitPacked = path => request('gitPacked', path)
  request.gitHash = path => request('gitHash', path)
  function reply({ id, value }) {
    const batch = active.get(id)
    if (!batch) {
      return
    }
    active.delete(id)
    if (batch.length > 1 && (!Array.isArray(value) || batch.length !== value.length)) {
      for (const item of batch) {
        item.reject(Error('Invalid batch reply'))
      }
    } else {
      batch.forEach((item, i) => item.resolve(batch.length === 1 ? value : value[i]))
    }
    schedule()
  }
  return { request, reply }
}
