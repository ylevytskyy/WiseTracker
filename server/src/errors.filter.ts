import { ArgumentsHost, Catch, ExceptionFilter, HttpException, Logger } from '@nestjs/common';
import type { Response } from 'express';

/** Never echoes parser or internal error text (it can quote the request body). */
@Catch()
export class SafeErrorFilter implements ExceptionFilter {
  private readonly log = new Logger('error');

  catch(exception: unknown, host: ArgumentsHost): void {
    const res = host.switchToHttp().getResponse<Response>();
    if (exception instanceof HttpException) {
      res.status(exception.getStatus()).json(exception.getResponse());
      return;
    }
    const status = (exception as { status?: unknown } | null)?.status;
    if (status === 400 || status === 413) {
      res.status(status).json({
        statusCode: status,
        message: status === 413 ? 'payload too large' : 'invalid JSON',
      });
      return;
    }
    this.log.error(`unhandled ${exception instanceof Error ? exception.name : 'error'}`);
    res.status(500).json({ statusCode: 500, message: 'internal error' });
  }
}
