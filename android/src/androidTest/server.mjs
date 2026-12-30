// The file server for MeteredNetworkTest. It runs on the computer that runs the emulator, not on
// the device, so that a connection breaks when the device loses its network.
//
//   node android/src/androidTest/server.mjs
//
// GET /reset           serve the first version, and forget the requests
// GET /change          serve the second version from now on, which has the same size
// GET /requests        the Range and If-Range headers of each request for the file so far
// GET /file            the file, slowly: about 20 seconds for all of it
// GET /unresumable     the same, from a server that doesn't identify the version
import http from 'node:http'
import { Readable } from 'node:stream'

const PORT = 8123
const CHUNK_SIZE = 64 * 1024
const FILE_SIZE = 40 * CHUNK_SIZE
const MS_PER_CHUNK = 500

let version = 'a'
let requests = []

async function * slowly (body) {
  for (let i = 0; i < body.length; i += CHUNK_SIZE) {
    yield body.subarray(i, i + CHUNK_SIZE)
    await new Promise(resolve => setTimeout(resolve, MS_PER_CHUNK))
  }
}

function serveFile (request, response, isResumable) {
  const { range, 'if-range': ifRange } = request.headers
  const etag = `"${version}"`
  const file = Buffer.alloc(FILE_SIZE, version)
  const start = range && ifRange === etag ? Number(range.match(/\d+/)[0]) : 0

  requests.push({ range, ifRange })
  response.writeHead(start > 0 ? 206 : 200, {
    ...(isResumable && { ETag: etag }),
    'Content-Length': FILE_SIZE - start,
    ...(start > 0 && { 'Content-Range': `bytes ${start}-${FILE_SIZE - 1}/${FILE_SIZE}` }),
  })
  Readable.from(slowly(file.subarray(start))).pipe(response)
}

const routes = {
  '/reset': () => {
    version = 'a'
    requests = []
  },
  '/change': () => { version = 'b' },
  '/requests': () => requests,
}

http.createServer((request, response) => {
  if (request.url === '/file')
    serveFile(request, response, true)
  else if (request.url === '/unresumable')
    serveFile(request, response, false)
  else
    response.end(JSON.stringify(routes[request.url]() ?? 'ok'))
}).listen(PORT)
