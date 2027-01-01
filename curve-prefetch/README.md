# Create Curve Prefetch

Server-only NeoForge companion for the Create 6.0.10 tag on Minecraft 1.21.1.
This directory builds independently so the original client and server Create
artifacts and all existing mixins stay in place. The deployment target is
Java 21, NeoForge 21.1.262 and Youer. No client packets or commands are added.

A promotion to block ticking or a load at that status queues a chunk coordinate.
During level ticks the server checks already available chunks without waiting.
For primary Create tracks it derives the target chunks from the same raster
and origin as TrackBlockEntity.manageFakeTracksAlong. It uses short-lived
radius-zero FULL tickets for absent neighbors within eight chunks. These tickets
do not promote recipients to block ticking. No changes are made to Create's
block operations, keep-alive calls, add/remove paths or update cadence.

Each dimension tracks at most 256 owner candidates for up to 12 ticks, scans
up to 48 per tick, visits at most 12 primary curves per tick and keeps up to
24 recent requests. No new hints are submitted at a mean tick time of 50 ms
or more. The limit is one per tick at 42 ms and three below. Hints expire
after 14 ticks. A late or skipped hint leaves the normal synchronous path
available. No chunk data or ticket state is persisted by this module.

Build with a mapped server classpath including Create 6.0.10, Ponder and the
NeoForge libraries. Use absolute classpath entries.

    bash curve-prefetch/build.sh "$CLASSPATH"

Place only the generated build/Create-Curve-Prefetch.jar from this directory
in the dedicated server mods directory. Remove that companion while stopped
to disable it. The original Create JAR stays installed.

Check the CurvePrefetch log counters and compare main-thread chunk waits in
flight recordings under comparable traffic. Issued requests are not confirmed
hits. Changing the time of a load may affect observers of chunk lifecycle
events. Test your own plugin and mod set before production use.
