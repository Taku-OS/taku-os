// musl is the kernel's executable. Route Node child_process.fork back through verification.
process.execPath = '/system_ext/bin/taku-acp-run'
process.argv[0] = process.execPath
