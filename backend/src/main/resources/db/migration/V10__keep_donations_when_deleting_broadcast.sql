-- 방송을 지우면 후원 기록(결제 결과)까지 함께 지워지던 것을 막는다. 후원이 남은 방송은 DB도 삭제를 거절한다
ALTER TABLE donations DROP CONSTRAINT donations_broadcast_id_fkey;
ALTER TABLE donations
    ADD CONSTRAINT donations_broadcast_id_fkey FOREIGN KEY (broadcast_id) REFERENCES broadcasts (id);
