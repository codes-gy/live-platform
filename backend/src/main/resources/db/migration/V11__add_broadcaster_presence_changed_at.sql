-- 방송자가 마지막으로 나가거나 들어온 시각. 앞선 이탈의 유예 확인이 그 뒤에 새로 시작된 이탈을 끝내지 않게 한다.
-- 서버가 여러 대면 이탈 웹훅을 받는 서버가 매번 다를 수 있어 메모리가 아니라 DB에 둔다
ALTER TABLE broadcasts ADD COLUMN broadcaster_presence_changed_at TIMESTAMPTZ;
