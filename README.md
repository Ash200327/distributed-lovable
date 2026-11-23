# Distributed Lovable: AI-Powered Full-Stack Web IDE & Execution Engine

[![Java 21](https://img.shields.io/badge/Java-21-orange.svg)](https://openjdk.org/)
[![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.4+-brightgreen.svg)](https://spring.io/projects/spring-boot)
[![Kubernetes](https://img.shields.io/badge/Kubernetes-K3s%20%2F%20GKE-326CE5.svg)](https://kubernetes.io/)
[![Apache Kafka](https://img.shields.io/badge/Apache%20Kafka-Distributed%20Saga-black.svg)](https://kafka.apache.org/)
[![Spring AI](https://img.shields.io/badge/Spring%20AI-OpenAI%20GPT--4o-blue.svg)](https://spring.io/projects/spring-ai)
[![MinIO](https://img.shields.io/badge/MinIO-Object%20Storage-red.svg)](https://min.io/)
[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](LICENSE)

An enterprise-grade, distributed microservices platform modeled after **Lovable.dev**. It empowers users to prompt an AI architect, generate production-ready React applications with TypeScript, Tailwind CSS, and daisyUI, and preview them live in real time via dynamic, isolated Kubernetes runner pods.

---

## 🏗️ System Architecture

```mermaid
flowchart TD
    Client["Client (project-companion Web IDE)"] -->|Public Traffic| Ingress["NGINX Ingress Controller"]
    
    subgraph EdgeRouting ["Routing & Gateway"]
        Ingress -->|"api.yourdomain.com"| Gateway["API Gateway (Spring Cloud WebFlux)"]
        Ingress -->|"*.previews.yourdomain.com"| NodeProxy["Wildcard Node.js Proxy"]
        Ingress -->|"yourdomain.com"| Frontend["React Frontend (Nginx)"]
    end

    subgraph CoreServices ["Core Services (lovable-core)"]
        Gateway -->|"Order -1 JWT Filter"| AccountSvc["Account Service (:8081)"]
        Gateway --> WorkspaceSvc["Workspace Service (:8082)"]
        Gateway --> IntelligenceSvc["Intelligence Service (:8083)"]
        ConfigSvc["Config Service (:8888)"] -.->|Git Configuration| CoreServices

        IntelligenceSvc -->|Feign: Token Quotas| AccountSvc
        IntelligenceSvc -->|Feign: Context Retrieval| WorkspaceSvc
        WorkspaceSvc -->|Feign: Project Limits| AccountSvc

        IntelligenceSvc -->|"Kafka: file-storage-request-event"| Kafka["Apache Kafka"]
        Kafka -->|"Event Listener"| WorkspaceSvc
        WorkspaceSvc -->|"Kafka: file-store-responses"| Kafka
        Kafka -->|"Saga Confirmation"| IntelligenceSvc

        AccountSvc --> DB_Acc[("PostgreSQL: Users, Plans, Subs")]
        WorkspaceSvc --> DB_Work[("PostgreSQL: Projects, Files")]
        WorkspaceSvc --> MinIO[("MinIO: Object Storage")]
        WorkspaceSvc --> Redis[("Redis: Preview Routing")]
        IntelligenceSvc --> DB_Intel[("PostgreSQL: ChatSessions, Usage")]
    end

    subgraph PreviewRunners ["Dynamic Sandbox (lovable-previews)"]
        NodeProxy -->|"route:{hostname} in Redis"| RunnerPod["Runner Pod Pool (Port 5173)"]
        WorkspaceSvc -->|"Fabric8 K8s API"| RunnerPod
        MinIO -.->|"mc mirror --watch"| RunnerPod
    end
```

---

## 🚀 Key Engineering Highlights

### 1. Dynamic Kubernetes Runner Pool & Zero-Cold-Start Previews
- Maintains a pre-warmed pool of multi-container pods labeled `status: idle` in the `lovable-previews` namespace.
- Each runner pod contains two cooperative containers:
  - **`syncer` (`minio/mc`)**: Runs a persistent `mc mirror --watch` against MinIO, auto-syncing file edits into the `/app` volume in real time.
  - **`runner` (`node:20-alpine`)**: Executes `npm run dev -- --host 0.0.0.0 --port 5173` to provide instant Vite Hot Module Replacement (HMR).
- When a user clicks **"Run Preview"**, [`KubernetesDeploymentServiceImpl`](src/main/java/com/codingshuttle/distributed_lovable/workspace_service/service/impl/KubernetesDeploymentServiceImpl.java) claims an idle pod via the **Fabric8 Kubernetes API**, labels it `status: busy`, and registers a route into Redis (`route:project-123.previews.domain -> podIP:5173`).
- A high-throughput **Node.js reverse proxy** intercepts wildcard HTTP and WebSocket connections, streaming live updates directly to the embedded iframe.

### 2. Asynchronous Kafka File Storage Saga
- Code generation involves multi-file atomic edits. When the Spring AI model streams completions containing `<file path="...">` tags, an asynchronous distributed saga is triggered.
- `intelligence-service` emits a `FileStoreRequestEvent` to Kafka.
- `workspace-service` consumes the event, enforces idempotency against a `processed_events` table, persists the file payload in MinIO and metadata in PostgreSQL, and replies with a `FileStoreResponseEvent`.
- Ensures zero data loss, eventual consistency, and clean failure rollbacks.

### 3. Native Spring AI & OpenAI GPT-4o Integration
- Employs Spring AI's `ChatClient` with custom advisors (`FileTreeContextAdvisor`) to inject the live workspace directory tree into the LLM context.
- Provides function tool calling (`read_files`) allowing the model to selectively inspect existing source files before editing.
- Strict XML streaming parser processes thoughts, tool invocations, and code blocks with token usage tracking.

### 4. Pluggable Payment & Subscription Engine (Razorpay / Mock)
- Clean Strategy Pattern implementation with [`PaymentProcessor`](src/main/java/com/codingshuttle/distributed_lovable/account_service/service/PaymentProcessor.java).
- Fully supports **Razorpay Subscriptions (Test Mode)** for Indian and international payments with HMAC-SHA256 signature verification.
- Includes an in-memory `MockPaymentProcessor` for one-click plan upgrades during local development and testing.

---

## 📦 Microservices Matrix

| Microservice | Technology | Port | Responsibilities |
| :--- | :--- | :--- | :--- |
| **`api-gateway`** | Spring Cloud Gateway (WebFlux) | `8080` | Central entry point, path routing, JWT validation (`GatewayJwtAuthFilter`, order `-1`), CORS origin pattern filtering. |
| **`config-service`** | Spring Cloud Config Server | `8888` | Remote configuration server backed by Git repository. |
| **`discovery-service`** | Netflix Eureka | `8761` | Service discovery for local development (disabled in Kubernetes). |
| **`account-service`** | Spring MVC, Spring Data JPA, PostgreSQL | `8081` | Authentication (BCrypt + JWT), user profiles, Razorpay/Stripe billing and subscription lifecycles. |
| **`workspace-service`** | Spring MVC, MinIO, Fabric8 K8s, Redis | `8082` | Project management, workspace file tree, ZIP export, Kubernetes pod pool claiming. |
| **`intelligence-service`** | Spring AI, OpenAI GPT-4o, Kafka | `8083` | AI prompt engineering, SSE chat streaming, tool-calling loop, saga orchestration. |
| **`common-lib`** | Spring Boot Shared Library | — | Shared security filters, JWT principal resolution, shared DTOs, and global exception handlers. |

---

## 🛠️ Local Development & Quickstart

### Prerequisites
- JDK 21+
- Node.js 20+
- Docker & Docker Compose (or Minikube / K3s)

### 1. Clone & Configure Secrets
```bash
git clone https://github.com/<your-username>/distributed-lovable.git
cd distributed-lovable

# Copy environment template
cp k8s/.env.example k8s/.env
# Fill in your OPENAI_API_KEY and RAZORPAY_KEY_ID in k8s/.env
```

### 2. Build and Install Shared Library
```bash
cd common-lib
./mvnw clean install -DskipTests
cd ..
```

### 3. Build Container Images (via Jib)
```bash
# Build account-service
cd account-service
./mvnw compile jib:dockerBuild
```

---

## 📜 License
This project is licensed under the MIT License.
