import { Database } from 'bun:sqlite';
import { existsSync } from 'node:fs';

// Apple's system SQLite fails open handles with SQLITE_IOERR_VNODE once their file is
// replaced or moved, so use Homebrew's on macOS. Must run before any Database is opened.

/** True when a non-Apple SQLite is loaded, or on other platforms. */
export let reliableSqlite = process.platform !== 'darwin';

if (process.platform === 'darwin') {
  const lib = ['/opt/homebrew/opt/sqlite/lib/libsqlite3.dylib', '/usr/local/opt/sqlite/lib/libsqlite3.dylib']
    .find(p => existsSync(p));
  if (lib) reliableSqlite = Database.setCustomSQLite(lib);
  else console.warn('Homebrew sqlite not found, using macOS system SQLite (brew install sqlite)');
}
