package codex

import (
	"context"
	"encoding/json"
	"errors"
	"time"

	"github.com/hermeshai/hermesh/internal/runtime"
)

func (s *session) CanStopExactBackgroundTask(taskID, nativeItemID string) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.exactBackgroundTerminalLocked(taskID, nativeItemID) != nil
}

func (s *session) exactBackgroundTerminalLocked(taskID, nativeItemID string) *codexCmdState {
	if !s.Alive() || s.codexThreadID == "" || taskID == "" || nativeItemID != taskID || !s.turnCompleted || s.turnID != "" {
		return nil
	}
	// The native endpoint accepts a reusable PTY ID, not an item ID. Only use
	// it when no turn or child agent on this Codex thread can start another PTY.
	for _, subagent := range s.bgSubagents {
		if subagent.running {
			return nil
		}
	}
	st := s.bgCmds[taskID]
	if st == nil || st.itemID != nativeItemID || !st.boundItem || st.processID == "" || st.exactStop {
		return nil
	}
	return st
}

func (s *session) StopExactBackgroundTask(ctx context.Context, taskID, nativeItemID string) (bool, error) {
	ctx, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()

	s.mu.Lock()
	st := s.exactBackgroundTerminalLocked(taskID, nativeItemID)
	if st == nil {
		s.mu.Unlock()
		return false, nil
	}
	if err := ctx.Err(); err != nil {
		s.mu.Unlock()
		return false, err
	}
	id := s.nextID.Add(1)
	ack := make(chan rpcRes, 1)
	s.pending[id] = ack
	st.exactStop = true
	err := s.writeJSON(map[string]any{
		"id": id, "method": "thread/backgroundTerminals/terminate",
		"params": map[string]string{"threadId": s.codexThreadID, "processId": st.processID},
	})
	s.mu.Unlock()
	defer func() {
		s.mu.Lock()
		delete(s.pending, id)
		s.mu.Unlock()
	}()
	if err != nil {
		return false, err
	}
	select {
	case result := <-ack:
		if result.err != nil {
			return false, result.err
		}
		var reply struct {
			Terminated *bool `json:"terminated"`
		}
		if json.Unmarshal(result.result, &reply) != nil || reply.Terminated == nil {
			return false, errors.New("Codex did not acknowledge termination of the exact terminal")
		}
		// The native item lifecycle, not this request, settles the task row.
		return *reply.Terminated, nil
	case <-ctx.Done():
		return false, ctx.Err()
	case <-s.proc.Done():
		return false, runtime.ErrSessionClosed
	}
}
