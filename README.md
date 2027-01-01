# AlgoTrace
Visual step-through debugger for Java DSA learners. Team StackTrace, OpenVerse '26.

## Features
- Runs your own Java code (single file, optional keyboard input), with reference arrows
- Shows ArrayList, LinkedList, Stack, queues, HashMap/Set, TreeMap/Set, StringBuilder and static variables
- Line-by-line stepping, forward and back
- Call stack, local variables, objects and references
- Examples: linked list reversal, recursion, binary tree

## How it works
Browser -> Java HTTP server -> `javac -g` -> child JVM traced with the Java Debug Interface (JDI) -> JSON timeline.

## Run
    javac Server.java
    java Server
Open http://localhost:8080

## Limitations
- Demo-level isolation only (64 MB heap, about 8 s, 500 steps, non-root in Docker). Not a secure sandbox.
- Collections show up to 30 items. Threads and GUI programs are not supported.
- No database or AI explanations.

Built with AI assistance.
