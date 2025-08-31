MyShell – Java Unix-like Shell Simulator
========================================

Overview
--------
MyShell is a custom shell implemented in Java that simulates key operating system concepts.  
The project was developed in four phases:

1. Deliverable 1 – Basic Shell & Process Management
   - Built-in commands (cd, pwd, exit, echo, clear, ls, cat, mkdir, rmdir, rm, touch, kill)
   - Execution of external commands in foreground and background
   - Job control (jobs, fg, bg) with process tracking

2. Deliverable 2 – Process Scheduling
   - Round-Robin Scheduling with configurable time slice (quantum)
   - Priority Scheduling with preemption and FCFS tie-breaking
   - Performance metrics: waiting time, turnaround time, response time

3. Deliverable 3 – Memory Management & Synchronization
   - Paging system with FIFO and LRU page replacement algorithms
   - Page fault tracking and memory overflow simulation
   - Producer-Consumer synchronization demo using semaphores and mutexes

4. Deliverable 4 – Integration & Security
   - Command piping (ls | grep txt | sort)
   - User authentication with roles:
       * admin / admin123 → full permissions
       * user / user123   → restricted permissions
   - File permission management: restrict user writes to system/ folder
   - Integration of all previous deliverables into a cohesive shell

Features
--------
- Cross-platform Java program (tested on Windows & Linux)
- Built-in job table for background jobs with per-job log files
- Foreground and background execution with &
- Simulated process scheduling (rr and prio commands)
- Simulated paging and page replacement (memtest command)
- Producer-Consumer synchronization demo (pc command)
- Secure shell login (login, logout, whoami)
- File permission model (read/write restrictions based on user role)
- Simple piping support (cmd1 | cmd2 | cmd3)

Build and Run Instructions
--------------------------
Prerequisites:
- Java 11+ (uses Process.pid())

Compile:
    javac MyShell.java

Run:
    java MyShell

Login:
- At startup, you will be prompted for a username and password.
- Example:
    Username: user
    Password: user123

Usage Examples
--------------

Built-in Commands:
    pwd
    mkdir demo
    cd demo
    touch notes.txt
    ls
    cat notes.txt
    rm notes.txt
    cd ..
    rmdir demo

Foreground vs Background Jobs:
    ping 127.0.0.1 -n 5 &
    jobs
    fg 1
    kill <pid>

Scheduling:
    rr 3 100
    prio

Memory Management:
    memtest fifo 3 10
    memtest lru 4 12

Producer-Consumer Synchronization:
    pc 3 2 8 2

Piping:
    ls | grep .java | sort
    cat MyShell.java | grep class | sort

Security and Permissions:
    login user user123
    touch system/core.cfg       # Permission denied
    logout
    login admin admin123
    touch system/core.cfg       # Success
    ls system

File Structure
--------------
- MyShell.java → Main shell implementation (all deliverables integrated)
- .myshell-logs/ → Background job logs (created at runtime)

Known Limitations
-----------------
- No full POSIX parsing (advanced quoting, globbing *, env variables not supported)
- Limited TTY job control (no Ctrl+Z stop/resume on Windows; simplified simulation)
- Piping only supports simple command chaining (no redirection >, >>)
- Permission model simplified (restrictions mainly on system/ folder)

Authors
-------
- Implemented by: Sauhard Shakya
- Course: Advanced Programming Languages – Deliverables 1–4
