import { Database } from 'bun:sqlite';
import { existsSync } from 'node:fs';

// Apple's system SQLite fails open handles with SQLITE_IOERR_VNODE once their file is
// replaced or moved, so require Homebrew's on macOS. Must run before any Database is opened.
if (process.platform === 'darwin') {
  const lib = ['/opt/homebrew/opt/sqlite/lib/libsqlite3.dylib', '/usr/local/opt/sqlite/lib/libsqlite3.dylib']
    .find(p => existsSync(p));
  if (!lib) throw new Error('Homebrew SQLite not found; run: brew install sqlite');
  Database.setCustomSQLite(lib);
}
