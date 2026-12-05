// E2E 전에 프런트(→ 백엔드 → DB)가 응답할 때까지 기다린다(docker-compose.e2e.yml의 e2e 컨테이너에서 실행).
const base = process.env.E2E_BASE_URL ?? "http://localhost:3000";
const deadline = Date.now() + 180_000;

while (Date.now() < deadline) {
  try {
    const res = await fetch(`${base}/api/broadcasts`);
    if (res.ok) {
      console.log(`ready: ${base}/api/broadcasts ${res.status}`);
      process.exit(0);
    }
    console.log(`waiting: ${res.status}`);
  } catch (e) {
    console.log(`waiting: ${e.cause?.code ?? e.message}`);
  }
  await new Promise((r) => setTimeout(r, 3000));
}
console.error("timeout: 서비스가 180초 안에 뜨지 않았습니다");
process.exit(1);
