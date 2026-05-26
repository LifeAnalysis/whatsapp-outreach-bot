import { startServer } from "./server";

export async function cli(): Promise<void> {
  startServer();
}

if (require.main === module) {
  cli().catch((error) => {
    console.error(error);
    process.exit(1);
  });
}
