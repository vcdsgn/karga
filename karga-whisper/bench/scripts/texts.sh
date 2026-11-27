#!/bin/bash
# Ground-truth texts (BRIEF.md use cases: approvals, slash commands,
# background jobs, reminders, terminal work). Keep in sync with wer.py.
# The repository keeps no recordings (K64). To run the benchmark, record
# yourself reading these lines as 16 kHz mono PCM16 WAV files named
# <key>.wav in ../samples/, plus three seconds of silence (edge_silence.wav)
# and of noise (edge_noise.wav). They stay untracked (samples/.gitignore).
declare -A TEXTS=(
  [brief1_approval]="The deployment finished. Check the staging dashboard and approve the rollout if the error rate looks fine."
  [brief2_slash]="Start a fresh session for the pairing work and show me the session list."
  [brief3_background]="Summarize today's cron results and send me the table when it is ready."
  [brief4_reminder]="What is on my calendar tomorrow morning? Also queue a reminder for the dentist at nine."
  [brief5_terminal]="The wifi keeps dropping on the second floor. Open a terminal and run the diagnostic script from the tools folder."
  [short_ping]="Approve the rollout."
)
declare -A ORDER=( [1]=brief1_approval [2]=brief2_slash [3]=brief3_background [4]=brief4_reminder [5]=brief5_terminal )
