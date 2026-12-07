package scripted

import "context"

func (s *session) CanStopExactBackgroundTask(taskID, nativeItemID string) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	return taskID != "" && taskID == nativeItemID && s.Alive() && s.bgCancels[taskID] != nil
}

func (s *session) StopExactBackgroundTask(ctx context.Context, taskID, nativeItemID string) (bool, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if err := ctx.Err(); err != nil {
		return false, err
	}
	if taskID == "" || taskID != nativeItemID || !s.Alive() || s.bgCancels[taskID] == nil {
		return false, nil
	}
	ch := s.bgCancels[taskID]
	delete(s.bgCancels, taskID)
	close(ch)
	return true, nil
}
