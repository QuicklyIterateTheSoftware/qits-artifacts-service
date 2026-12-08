#!/bin/sh
# The qits-artifacts image's entrypoint: it puts the heap and direct-memory caps on the command line
# and execs the service. The -Dquarkus.http.host flag is the image's old ENTRYPOINT, verbatim.
set -eu

# THE HEAP AND DIRECT-MEMORY CAPS (qits-3558, the qits-edge recipe of qits-2986). Left alone, the
# native image takes 80% of the container's memory limit for heap and lets direct buffers grow to
# the heap's size again. Since `ingress: direct` (qits-3289) this service ends TLS itself, and Netty
# encrypts every blob chunk in direct buffers, so heap + direct + stacks overran 768m and swarm's
# cgroup killed the service on every pull of a 695 MB layer.
#
# The values are in .config/qits/deployments.yml, at `memory:`, with how they were sized. Change a
# cap and `memory:` together, and keep `memory:` above heap + direct.
#
# They live HERE because a native image reads no JAVA_TOOL_OPTIONS, so a cap has to be on this
# command line.
#
# Direct memory is capped twice, at the same value, because two counters exist.
# -XX:MaxDirectMemorySize is SubstrateVM's own runtime option and bounds every
# ByteBuffer.allocateDirect. Netty in a Quarkus native image allocates WITHOUT that path (Unsafe on,
# DirectByteBuffer's raw constructor), so it counts its pooled buffers against a counter of its own,
# whose limit is -Dio.netty.maxDirectMemory or else an estimate that does not see the first flag.
# Netty reads it at run time, so the -D here is the one it uses. In BYTES: Netty parses it with
# Long.parseLong, and a `256m` would be dropped with a warning, which means no cap.
heap_mib=1024
direct_mib=768

exec /work/qits-artifacts -Dquarkus.http.host=0.0.0.0 \
  -Xmx"${heap_mib}m" -XX:MaxDirectMemorySize="${direct_mib}m" \
  -Dio.netty.maxDirectMemory="$((direct_mib * 1024 * 1024))" "$@"
