# Indus Trend Social Service

Standalone Spring Boot service for authenticated AI image generation, review, and Facebook Page publishing.

- Default port: `8097`
- Database schema: `industrendindia`
- Flyway table: `flyway_social_history`
- Image provider: fal.ai queue API (`fal-ai/nano-banana-2` for text and `fal-ai/nano-banana-2/edit` when reference images are supplied)
- Publishing provider: Meta Graph API Page Photos endpoint
- Authentication: admin session validation through `industrend-identity-service`

Provider credentials are loaded at runtime from `industrend-config-service`; never commit API keys or Page access tokens.

Required runtime configuration:

- `social.fal.api_key` — fal.ai key, stored as a secret
- `social.fal.model` — optional text model override
- `social.fal.edit_model` — optional image-edit model override
- `social.fal.resolution` — optional `1K`, `2K` or `4K` (defaults to `2K`)
- `social.fal.output_format` — optional `jpeg`, `png` or `webp` (defaults to `jpeg`)
