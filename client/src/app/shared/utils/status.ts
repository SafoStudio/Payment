export function userStatusClass(status: string): string {
  switch (status) {
    case 'ACTIVE':
      return 'status--active';
    case 'BLOCKED':
      return 'status--blocked';
    case 'DELETED':
      return 'status--deleted';
    default:
      return '';
  }
}
